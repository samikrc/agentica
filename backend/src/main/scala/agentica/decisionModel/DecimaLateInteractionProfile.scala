package agentica.decisionModel

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import ai.onnxruntime.{OnnxTensor, OrtSession}
import java.text.Normalizer
import scala.util.Using

/**
 *  Serialised decima-family request.
 *  @param stateIds    Token ids of the rendered state text (special tokens included).
 *  @param choiceRows  One token-id row per option, unpadded.
 *  @param stateText   The rendered state encoder input (diagnostics/parity).
 *  @param choiceTexts The rendered per-choice encoder inputs (diagnostics/parity).
 *  @param truncated   Whether the state text exceeded the token budget.
 */
case class DecimaEncoded(
    stateIds:    Array[Long],
    choiceRows:  Array[Array[Long]],
    stateText:   String,
    choiceTexts: List[String],
    truncated:   Boolean
)

/**
 *  Raw decima scorer outputs: per-option scores and pooled embeddings.
 *  @param s Per-option raw scores.
 *  @param z Per-option pooled embeddings feeding the ordinal head.
 */
case class DecimaRaw(s: Array[Float], z: Array[Array[Float]])

/**
 *  The decima-family late-interaction contract: state and each choice are encoded
 *  separately through a shared e5 encoder, then combined in a cross-attention
 *  scorer — so option ordering cannot affect scores by construction. Score
 *  questions use the cumulative-link ordinal head whose weights ship in
 *  `decima.json`. Mirrors `decima/runtime.py`.
 *
 *  @param encoderSession   The shared text encoder session.
 *  @param scorerSession    The late-interaction scorer session.
 *  @param padId            Vocabulary id of the pad token.
 *  @param temperature      Score temperature applied before the heads.
 *  @param maxStateTokens   State encoder token budget.
 *  @param maxChoiceTokens  Per-choice encoder token budget.
 *  @param questionInState  Whether the question is prepended to the state text.
 *  @param questionInChoice Whether the question is prepended to each choice text.
 *  @param choiceFit        Whether fitted (question-shortened) choice rendering is default.
 *  @param statePrefix      Encoder prefix for the state text (e.g. `query: `).
 *  @param choicePrefix     Encoder prefix for choice texts (e.g. `passage: `).
 *  @param ordGW            Ordinal head weight vector for the mean embedding.
 *  @param ordGB            Ordinal head bias for the mean embedding.
 *  @param ordGapW          Ordinal head weight vector for per-level gaps.
 *  @param ordGapB          Ordinal head bias for per-level gaps.
 */
class DecimaLateInteractionProfile(
    encoderSession:   OrtSession,
    scorerSession:    OrtSession,
    padId:            Long,
    temperature:      Double,
    maxStateTokens:   Int,
    maxChoiceTokens:  Int,
    questionInState:  Boolean,
    questionInChoice: Boolean,
    choiceFit:        Boolean,
    statePrefix:      String,
    choicePrefix:     String,
    ordGW:            Array[Double],
    ordGB:            Double,
    ordGapW:          Array[Double],
    ordGapB:          Double
) extends DecisionModelProfile
{

    override type Encoded = DecimaEncoded
    override type Raw     = DecimaRaw

    /**
     *  NFC-normalises and strips text, matching decima/normalize.py for non-Persian/Arabic input.
     *  @param text Raw text.
     *  @return Normalised text.
     */
    private def nfc(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFC).strip

    /**
     *  Encodes text with special tokens, truncating to `maxLen` the way HuggingFace
     *  does: body cut so that body + special tokens fit the budget exactly.
     *  @param tokenizer The e5 tokenizer.
     *  @param text      Input text.
     *  @param maxLen    Token budget including special tokens.
     *  @return Token ids and whether truncation happened.
     */
    private def encodeSpecial(tokenizer: HuggingFaceTokenizer, text: String, maxLen: Int): (Array[Long], Boolean) =
    {
        val ids = tokenizer.encode(text, true, false).getIds
        if (ids.length <= maxLen)
        {
            (ids, false)
        }
        else
        {
            (ids.take(maxLen - 1) :+ ids.last, true)
        }
    }

    /**
     *  Renders the state text with question and prefix per the artifact config.
     *  @param question The typed question.
     *  @param state    The decision state.
     *  @return Rendered encoder input.
     */
    private def stateText(question: String, state: String): String =
    {
        val body = if (questionInState) s"$question\n$state" else state
        statePrefix + nfc(body)
    }

    /**
     *  Renders choice texts exactly like decima/render.py: `prefix + "question choice"`,
     *  with the fitted fallback (question shortened at a word boundary) when the plain
     *  rendering either is configured as fitted or collides token-wise across options.
     *  @param tokenizer The e5 tokenizer.
     *  @param question  The typed question.
     *  @param choices   Option descriptions in decision order.
     *  @return One rendered encoder input per choice.
     */
    private def choiceTexts(tokenizer: HuggingFaceTokenizer, question: String, choices: List[String]): List[String] =
    {
        val qhead = if (questionInChoice) s"$question " else ""
        val legacy = choices.map(c => choicePrefix + nfc(s"$qhead$c".strip))
        if (!choiceFit)
        {
            val rows = legacy.map(t => encodeSpecial(tokenizer, t, maxChoiceTokens)._1.toList).distinct
            if (rows.size == legacy.size)
            {
                return legacy
            }
        }
        choices.map { c =>
            val full = choicePrefix + nfc(s"$qhead$c".strip)
            val fullLen = tokenizer.encode(full, true, false).getIds.length
            if (fullLen <= maxChoiceTokens)
            {
                full
            }
            else
            {
                val opt   = nfc(c)
                val words = nfc(question).split("\\s+").toVector
                var lo = 0
                var hi = words.length
                while (lo < hi)
                {
                    val mid = (lo + hi + 1) / 2
                    val candidate = s"$choicePrefix${words.take(mid).mkString(" ")} … $opt"
                    if (tokenizer.encode(candidate, true, false).getIds.length <= maxChoiceTokens)
                    {
                        lo = mid
                    }
                    else
                    {
                        hi = mid - 1
                    }
                }
                if (lo > 0)
                {
                    s"$choicePrefix${words.take(lo).mkString(" ")} … $opt"
                }
                else
                {
                    choicePrefix + opt
                }
            }
        }
    }

    /**
     *  Serialises one request into decima encoder inputs: the rendered state text and
     *  one rendered text per option, each tokenised with special tokens and HF-style
     *  truncation. `kind` does not affect encoding — it only selects the output head.
     *  @param tokenizer The e5 tokenizer.
     *  @param state     Free-text decision state.
     *  @param question  The typed question.
     *  @param options   Option descriptions in decision order.
     *  @param kind      Decision kind; unused here, documented for contract completeness.
     *  @return Token rows, rendered texts and the truncation flag.
     */
    override def encode(tokenizer: HuggingFaceTokenizer, state: String, question: String, options: List[String], kind: DecisionKind): DecimaEncoded =
    {
        val rendered = stateText(question, state)
        val (stateIds, truncated) = encodeSpecial(tokenizer, rendered, maxStateTokens)
        val texts = choiceTexts(tokenizer, question, options)
        val rows  = texts.map(t => encodeSpecial(tokenizer, t, maxChoiceTokens)._1).toArray
        DecimaEncoded(stateIds, rows, rendered, texts, truncated)
    }

    /**
     *  Runs the shared e5 encoder over a batch of token rows, padding to the
     *  widest row. Attention masking makes padding inert.
     *  @param rows Token-id rows of varying length.
     *  @return Token-level hidden states `[rows, width, hidden]`.
     */
    private def encodeBatch(rows: Array[Array[Long]]): Array[Array[Array[Float]]] =
    {
        val width = rows.map(_.length).max
        val ids  = rows.map(r => r.padTo(width, padId))
        val mask = rows.map(r => Array.fill(r.length)(1L) ++ Array.fill(width - r.length)(0L))
        Using.Manager { use =>
            val idsT  = use(OnnxTensor.createTensor(onnxEnv, ids))
            val maskT = use(OnnxTensor.createTensor(onnxEnv, mask))
            val inputs = java.util.Map.of("input_ids", idsT, "attention_mask", maskT)
            val result = use(encoderSession.run(inputs))
            result.get(0).getValue.asInstanceOf[Array[Array[Array[Float]]]]
        }.get
    }

    /**
     *  Runs the decima two-graph inference: state and choices through the shared
     *  encoder, then late-interaction scoring.
     *  @param encoded Output of [[encode]].
     *  @return Per-option raw scores and pooled embeddings.
     */
    override def infer(encoded: DecimaEncoded): DecimaRaw =
    {
        val stateH  = encodeBatch(Array(encoded.stateIds))
        val choiceH = encodeBatch(encoded.choiceRows)

        val stateMask  = Array(Array.fill(stateH(0).length)(1L))
        val choiceMask = encoded.choiceRows.map(r => Array.fill(r.length)(1L) ++ Array.fill(choiceH(0).length - r.length)(0L))

        Using.Manager { use =>
            val stateHT  = use(OnnxTensor.createTensor(onnxEnv, stateH))
            val stateMT  = use(OnnxTensor.createTensor(onnxEnv, stateMask))
            val choiceHT = use(OnnxTensor.createTensor(onnxEnv, choiceH))
            val choiceMT = use(OnnxTensor.createTensor(onnxEnv, choiceMask))
            val inputs   = java.util.Map.of(
                "state_h", stateHT,
                "state_mask", stateMT,
                "choice_h", choiceHT,
                "choice_mask", choiceMT
            )
            val result = use(scorerSession.run(inputs))
            DecimaRaw(
                result.get(0).getValue.asInstanceOf[Array[Float]],
                result.get(1).getValue.asInstanceOf[Array[Array[Float]]]
            )
        }.get
    }

    /**
     *  Cumulative-link ordinal head, mirroring `DecimaOnnx.ordinal` line for line.
     *  @param s Temperature-scaled per-option scores.
     *  @param z Per-option pooled embeddings from the scorer.
     *  @return Log-probabilities over the rubric levels.
     */
    private def ordinal(s: Array[Double], z: Array[Array[Float]]): Array[Double] =
    {
        val k        = s.length
        val width    = z(0).length
        val sm       = softmax(s)
        val expected = sm.zipWithIndex.map((p, i) => p * i).sum - (k - 1) / 2.0
        val zMean    = Array.tabulate(width)(col => z.map(row => row(col).toDouble).sum / k)
        val g        = zMean.zip(ordGW).map((a, b) => a * b).sum + ordGB + expected
        val gaps     = z.map(row => softplus(row.map(_.toDouble).zip(ordGapW).map((a, b) => a * b).sum + ordGapB) + 1e-3)
        val cumsum   = gaps.scanLeft(0.0)(_ + _).tail
        val theta    = cumsum.dropRight(1).map(_ - gaps.sum / 2)
        val sig      = theta.map(t => sigmoid(g - t))
        val p        = Array.tabulate(k)(i =>
            if (i == 0) 1.0 - sig.head
            else if (i == k - 1) sig.last
            else sig(i - 1) - sig(i)
        )
        val logp = p.map(x => math.log(math.max(x, 1e-7)))
        logSoftmax(logp)
    }

    /** Softplus activation. @param x Input. @return log(1+e^x). */
    private def softplus(x: Double): Double = math.log1p(math.exp(x))

    /** Logistic sigmoid. @param x Input. @return 1/(1+e^-x). */
    private def sigmoid(x: Double): Double = 1.0 / (1.0 + math.exp(-x))

    /**
     *  Full decima-profile decision: serialise, run the two-graph inference, apply
     *  the per-kind head (softmax for choice/noul, cumulative-link ordinal for score).
     *  @param tokenizer The e5 tokenizer.
     *  @param request   The original typed decision request.
     *  @param ordered   Options in canonical decision order (noul pre-sorted false-first).
     *  @return Per-option probabilities in `ordered` order, and the truncation flag.
     */
    override def decide(tokenizer: HuggingFaceTokenizer, request: DecisionRequest, ordered: List[DecisionOption]): (Array[Double], Boolean) =
    {
        val encoded = encode(tokenizer, request.state, request.question, ordered.map(_.description), request.kind)
        val raw     = infer(encoded)

        val scaled = raw.s.map(x => x.toDouble / temperature)
        val logProbs = request.kind match
        {
            case DecisionKind.Score => ordinal(scaled, raw.z)
            case _                  => logSoftmax(scaled)
        }
        (logProbs.map(math.exp), encoded.truncated)
    }

    /** Releases both ONNX sessions. */
    override def close(): Unit =
    {
        encoderSession.close()
        scorerSession.close()
    }
}
