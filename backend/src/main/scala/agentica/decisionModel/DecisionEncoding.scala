package agentica.decisionModel

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import ai.onnxruntime.{OrtEnvironment, OnnxTensor, OrtSession}
import java.text.Normalizer
import scala.util.Using

/**
 *  Internal encoding and inference pipelines for the supported decision-model
 *  profiles. Everything here is implementation detail of [[DecisionModel]]:
 *  each profile has an explicit, self-contained pipeline mirroring its reference
 *  runtime — no generic ONNX abstraction.
 */
private[decisionModel] object DecisionEncoding
{

    // ─── Shared math ──────────────────────────────────────────────────────────

    /** Numerically stable softmax. @param logits Raw scores. @return Probabilities summing to 1. */
    private def softmax(logits: Array[Double]): Array[Double] =
    {
        val peak = logits.max
        val weights = logits.map(x => math.exp(x - peak))
        val total = weights.sum
        weights.map(_ / total)
    }

    /** Numerically stable log-softmax. @param logits Raw scores. @return Log-probabilities whose exponentials sum to 1. */
    private def logSoftmax(logits: Array[Double]): Array[Double] =
    {
        val peak = logits.max
        val shifted = logits.map(_ - peak)
        val logSum = math.log(shifted.map(math.exp).sum)
        shifted.map(_ - logSum)
    }

    // ─── Julia marker profile (mirrors julia15/encoding.py exactly) ───────────

    private[decisionModel] case class Encoded(ids: Array[Long], markers: Array[Long], qtype: Int, truncated: Boolean)

    /** Tokenises text without special tokens, blanking literal mask markers. @param tokenizer The Julia tokenizer. @param text Raw input text. @return Token ids without special tokens. */
    private def encodeText(tokenizer: HuggingFaceTokenizer, text: String): Array[Long] =
        tokenizer.encode(text.replace(DecisionModel.MaskToken, " "), false, false).getIds

    /**
     *  Serialises one request into the Julia marker layout: `<bos>` + typed question
     *  head + `<eos>`, then each option behind a `<mask>` marker, then the state.
     *  @return Token ids, marker positions, qtype id and the truncation flag.
     */
    private[decisionModel] def encodeJulia(
        tokenizer: HuggingFaceTokenizer,
        j:         DecisionModel.JuliaRuntime,
        state:     String,
        question:  String,
        options:   List[String],
        qtype:     Int,
        qtypeName: String
    ): Encoded =
    {
        val head      = encodeText(tokenizer, s"$qtypeName question: $question").map(_.toInt)
        val stateIds  = encodeText(tokenizer, state).map(_.toInt)
        val optionIds = options.map(x => encodeText(tokenizer, " " + x).map(_.toInt))

        var opts = optionIds.map(x => Array(j.maskId.toInt) ++ x.take(DecisionModel.MaxOptionTokens))
        var budget = j.headLength - opts.map(_.length).sum
        if (budget < 16)
        {
            val per = math.max(4, (j.headLength - 16) / opts.length)
            opts = opts.map(_.take(per))
            budget = j.headLength - opts.map(_.length).sum
        }

        val ids = scala.collection.mutable.ArrayBuffer[Int]()
        ids += j.clsId.toInt
        ids ++= head.take(math.max(8, budget))
        ids += j.sepId.toInt
        val markers = scala.collection.mutable.ArrayBuffer[Long]()
        for (opt <- opts)
        {
            markers += ids.length.toLong
            ids ++= opt
        }
        ids += j.sepId.toInt

        val room = j.maxLength - ids.length - 1
        if (room < 1)
        {
            throw new IllegalArgumentException("question/options exceed the model sequence budget; shorten descriptions")
        }
        val truncated = stateIds.length > room
        ids ++= stateIds.take(room)
        ids += j.sepId.toInt

        Encoded(ids.map(_.toLong).toArray, markers.toArray, qtype, truncated)
    }

    /**
     *  Runs the Julia ONNX graph for one serialised request.
     *  @return Raw logits, one per marker/option.
     */
    private[decisionModel] def inferJulia(env: OrtEnvironment, session: OrtSession, ids: Array[Long], markers: Array[Long], qtype: Int): Array[Float] =
    {
        val length = ids.length
        val nOpts  = markers.length
        Using.Manager { use =>
            val inputIds   = use(OnnxTensor.createTensor(env, Array(ids)))
            val attnMask   = use(OnnxTensor.createTensor(env, Array(Array.fill(length)(1L))))
            val markerPos  = use(OnnxTensor.createTensor(env, Array(markers)))
            val markerMask = use(OnnxTensor.createTensor(env, Array(Array.fill(nOpts)(true))))
            val qtypeT     = use(OnnxTensor.createTensor(env, Array(qtype.toLong)))
            val inputs     = java.util.Map.of(
                "input_ids", inputIds,
                "attention_mask", attnMask,
                "marker_pos", markerPos,
                "marker_mask", markerMask,
                "qtype", qtypeT
            )
            val result = use(session.run(inputs))
            result.get("logits").orElseThrow().getValue.asInstanceOf[Array[Array[Float]]](0).take(nOpts)
        }.get
    }

    /**
     *  Full Julia-profile decision: serialise, infer, softmax.
     *  @return Per-option probabilities in `ordered` order, and the truncation flag.
     */
    private[decisionModel] def juliaDecide(
        model:   DecisionModel,
        j:       DecisionModel.JuliaRuntime,
        request: DecisionRequest,
        ordered: List[DecisionOption]
    ): (Array[Double], Boolean) =
    {
        val (qtype, qtypeName) = request.kind match
        {
            case DecisionKind.Choice => (0, "choice")
            case DecisionKind.Score  => (1, "score")
            case DecisionKind.NoUl   => (2, "noul")
        }
        val encoded = encodeJulia(model.tokenizer, j, request.state, request.question, ordered.map(_.description), qtype, qtypeName)
        val logits  = inferJulia(onnxEnv, j.session, encoded.ids, encoded.markers, encoded.qtype)
        (softmax(logits.map(_.toDouble)), encoded.truncated)
    }

    // ─── Decima late-interaction profile (mirrors decima/runtime.py) ──────────

    /** NFC-normalises and strips text, matching decima/normalize.py for non-Persian/Arabic input. @param text Raw text. @return Normalised text. */
    private def nfc(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFC).strip

    /**
     *  Encodes text with special tokens, truncating to `maxLen` the way HuggingFace
     *  does: body cut so that body + special tokens fit the budget exactly.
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
     *  Runs the shared e5 encoder over a batch of token rows, zero-padding to the
     *  widest row. Attention masking makes padding inert.
     *  @return Token-level hidden states `[rows, width, hidden]`.
     */
    private def encodeBatch(env: OrtEnvironment, session: OrtSession, rows: Array[Array[Long]], padId: Long): Array[Array[Array[Float]]] =
    {
        val width = rows.map(_.length).max
        val ids  = rows.map(r => r.padTo(width, padId))
        val mask = rows.map(r => Array.fill(r.length)(1L) ++ Array.fill(width - r.length)(0L))
        Using.Manager { use =>
            val idsT  = use(OnnxTensor.createTensor(env, ids))
            val maskT = use(OnnxTensor.createTensor(env, mask))
            val inputs = java.util.Map.of("input_ids", idsT, "attention_mask", maskT)
            val result = use(session.run(inputs))
            result.get(0).getValue.asInstanceOf[Array[Array[Array[Float]]]]
        }.get
    }

    /** Renders the state text with question and prefix per the artifact config. @param d Decima runtime config. @param question The typed question. @param state The decision state. @return Rendered encoder input. */
    private def decimaStateText(d: DecisionModel.DecimaRuntime, question: String, state: String): String =
    {
        val body = if (d.questionInState) s"$question\n$state" else state
        d.statePrefix + nfc(body)
    }

    /**
     *  Renders choice texts exactly like decima/render.py: `prefix + "question choice"`,
     *  with the fitted fallback (question shortened at a word boundary) when the plain
     *  rendering either is configured as fitted or collides token-wise across options.
     */
    private def choiceTexts(
        tokenizer: HuggingFaceTokenizer,
        d:         DecisionModel.DecimaRuntime,
        question:  String,
        choices:   List[String]
    ): List[String] =
    {
        val qhead = if (d.questionInChoice) s"$question " else ""
        val legacy = choices.map(c => d.choicePrefix + nfc(s"$qhead$c".strip))
        if (!d.choiceFit)
        {
            val rows = legacy.map(t => encodeSpecial(tokenizer, t, d.maxChoiceTokens)._1.toList).distinct
            if (rows.size == legacy.size)
            {
                return legacy
            }
        }
        choices.map { c =>
            val full = d.choicePrefix + nfc(s"$qhead$c".strip)
            val fullLen = tokenizer.encode(full, true, false).getIds.length
            if (fullLen <= d.maxChoiceTokens)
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
                    val candidate = s"${d.choicePrefix}${words.take(mid).mkString(" ")} … $opt"
                    if (tokenizer.encode(candidate, true, false).getIds.length <= d.maxChoiceTokens)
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
                    s"${d.choicePrefix}${words.take(lo).mkString(" ")} … $opt"
                }
                else
                {
                    d.choicePrefix + opt
                }
            }
        }
    }

    /**
     *  Cumulative-link ordinal head, mirroring `DecimaOnnx.ordinal` line for line.
     *  @return Log-probabilities over the rubric levels.
     */
    private def ordinal(d: DecisionModel.DecimaRuntime, s: Array[Double], z: Array[Array[Float]]): Array[Double] =
    {
        val k        = s.length
        val width    = z(0).length
        val sm       = softmax(s)
        val expected = sm.zipWithIndex.map((p, i) => p * i).sum - (k - 1) / 2.0
        val zMean    = Array.tabulate(width)(j => z.map(row => row(j).toDouble).sum / k)
        val g        = zMean.zip(d.ordGW).map((a, b) => a * b).sum + d.ordGB + expected
        val gaps     = z.map(row => softplus(row.map(_.toDouble).zip(d.ordGapW).map((a, b) => a * b).sum + d.ordGapB) + 1e-3)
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
     *  Full decima-profile decision: render state and choice texts, encode through
     *  the shared encoder, score with late interaction, apply the per-kind head.
     *  @return Per-option probabilities in `ordered` order, and the truncation flag.
     */
    private[decisionModel] def decimaDecide(
        model:   DecisionModel,
        d:       DecisionModel.DecimaRuntime,
        request: DecisionRequest,
        ordered: List[DecisionOption]
    ): (Array[Double], Boolean) =
    {
        val env = onnxEnv
        val stateText = decimaStateText(d, request.question, request.state)
        val (stateIds, truncated) = encodeSpecial(model.tokenizer, stateText, d.maxStateTokens)
        val texts  = choiceTexts(model.tokenizer, d, request.question, ordered.map(_.description))
        val choiceRows = texts.map(t => encodeSpecial(model.tokenizer, t, d.maxChoiceTokens)._1)

        val stateH  = encodeBatch(env, d.encoderSession, Array(stateIds), d.padId)
        val choiceH = encodeBatch(env, d.encoderSession, choiceRows.toArray, d.padId)

        val stateMask  = Array(Array.fill(stateH(0).length)(1L))
        val choiceMask = choiceRows.toArray.map(r => Array.fill(r.length)(1L) ++ Array.fill(choiceH(0).length - r.length)(0L))

        val (s, z) = Using.Manager { use =>
            val stateHT  = use(OnnxTensor.createTensor(env, stateH))
            val stateMT  = use(OnnxTensor.createTensor(env, stateMask))
            val choiceHT = use(OnnxTensor.createTensor(env, choiceH))
            val choiceMT = use(OnnxTensor.createTensor(env, choiceMask))
            val inputs   = java.util.Map.of(
                "state_h", stateHT,
                "state_mask", stateMT,
                "choice_h", choiceHT,
                "choice_mask", choiceMT
            )
            val result = use(d.scorerSession.run(inputs))
            val scores = result.get(0).getValue.asInstanceOf[Array[Float]]
            val zs     = result.get(1).getValue.asInstanceOf[Array[Array[Float]]]
            (scores, zs)
        }.get

        val scaled = s.map(x => x.toDouble / d.temperature)
        val logProbs = request.kind match
        {
            case DecisionKind.Score => ordinal(d, scaled, z)
            case _                  => logSoftmax(scaled)
        }
        (logProbs.map(math.exp), truncated)
    }

    // The ONNX environment is a process-wide singleton in onnxruntime-java.
    /** The process-wide ONNX environment singleton. @return The shared ONNX Runtime environment. */
    private def onnxEnv: OrtEnvironment = OrtEnvironment.getEnvironment
}
