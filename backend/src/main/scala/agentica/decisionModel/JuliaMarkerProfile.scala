package agentica.decisionModel

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import ai.onnxruntime.{OnnxTensor, OrtSession}
import scala.util.Using

/**
 *  Serialised Julia-family request.
 *  @param ids       Token ids of the packed sequence.
 *  @param markers   Positions of the per-option `<mask>` tokens inside `ids`.
 *  @param qtype     Numeric question type (0 choice, 1 score, 2 noul).
 *  @param truncated Whether the state was cut to fit the sequence budget.
 */
case class JuliaEncoded(ids: Array[Long], markers: Array[Long], qtype: Int, truncated: Boolean)

/**
 *  The Julia-family marker contract: one packed sequence —
 *  `<bos>` + typed question head + `<eos>` + per-option `<mask>`-marked texts +
 *  `<eos>` + state + `<eos>` — with per-option logits gathered at the marker
 *  positions. Mirrors `julia15/encoding.py` exactly.
 *
 *  @param session    The decision-model ONNX session.
 *  @param maskId     Vocabulary id of `<mask>`.
 *  @param clsId      Vocabulary id of `<bos>` (sequence opener).
 *  @param sepId      Vocabulary id of `<eos>` (segment separator).
 *  @param maxLength  Total sequence budget in tokens.
 *  @param headLength Question+options budget in tokens.
 */
class JuliaMarkerProfile(
    session:    OrtSession,
    maskId:     Long,
    clsId:      Long,
    sepId:      Long,
    maxLength:  Int,
    headLength: Int
) extends DecisionModelProfile
{

    override type Encoded = JuliaEncoded
    override type Raw     = Array[Float]

    /**
     *  Tokenises text without special tokens, blanking literal mask markers.
     *  @param tokenizer The Julia tokenizer.
     *  @param text      Raw input text.
     *  @return Token ids without special tokens.
     */
    private def encodeText(tokenizer: HuggingFaceTokenizer, text: String): Array[Long] =
        tokenizer.encode(text.replace(InternalDecisionModel.MaskToken, " "), false, false).getIds

    /**
     *  Serialises one request into the Julia marker layout: `<bos>` + typed question
     *  head + `<eos>`, then each option behind a `<mask>` marker, then the state.
     *  @param tokenizer The Julia tokenizer.
     *  @param state     Free-text decision state.
     *  @param question  The typed question.
     *  @param options   Option descriptions in decision order.
     *  @param kind      Decision kind; mapped to the numeric qtype (0/1/2) and head label.
     *  @return Token ids, marker positions, qtype and the truncation flag.
     *  @throws IllegalArgumentException if head and options alone exceed the sequence budget.
     */
    override def encode(tokenizer: HuggingFaceTokenizer, state: String, question: String, options: List[String], kind: DecisionKind): JuliaEncoded =
    {
        val (qtype, qtypeName) = kind match
        {
            case DecisionKind.Choice => (0, "choice")
            case DecisionKind.Score  => (1, "score")
            case DecisionKind.NoUl   => (2, "noul")
        }
        val head      = encodeText(tokenizer, s"$qtypeName question: $question").map(_.toInt)
        val stateIds  = encodeText(tokenizer, state).map(_.toInt)
        val optionIds = options.map(x => encodeText(tokenizer, " " + x).map(_.toInt))

        var opts = optionIds.map(x => Array(maskId.toInt) ++ x.take(InternalDecisionModel.MaxOptionTokens))
        var budget = headLength - opts.map(_.length).sum
        if (budget < 16)
        {
            val per = math.max(4, (headLength - 16) / opts.length)
            opts = opts.map(_.take(per))
            budget = headLength - opts.map(_.length).sum
        }

        val ids = scala.collection.mutable.ArrayBuffer[Int]()
        ids += clsId.toInt
        ids ++= head.take(math.max(8, budget))
        ids += sepId.toInt
        val markers = scala.collection.mutable.ArrayBuffer[Long]()
        for (opt <- opts)
        {
            markers += ids.length.toLong
            ids ++= opt
        }
        ids += sepId.toInt

        val room = maxLength - ids.length - 1
        if (room < 1)
        {
            throw new IllegalArgumentException("question/options exceed the model sequence budget; shorten descriptions")
        }
        val truncated = stateIds.length > room
        ids ++= stateIds.take(room)
        ids += sepId.toInt

        JuliaEncoded(ids.map(_.toLong).toArray, markers.toArray, qtype, truncated)
    }

    /**
     *  Runs the Julia ONNX graph for one serialised request.
     *  @param encoded Output of [[encode]].
     *  @return Raw per-option logits, already temperature-scaled inside the exported graph.
     */
    override def infer(encoded: JuliaEncoded): Array[Float] =
    {
        val length = encoded.ids.length
        val nOpts  = encoded.markers.length
        Using.Manager { use =>
            val inputIds   = use(OnnxTensor.createTensor(onnxEnv, Array(encoded.ids)))
            val attnMask   = use(OnnxTensor.createTensor(onnxEnv, Array(Array.fill(length)(1L))))
            val markerPos  = use(OnnxTensor.createTensor(onnxEnv, Array(encoded.markers)))
            val markerMask = use(OnnxTensor.createTensor(onnxEnv, Array(Array.fill(nOpts)(true))))
            val qtypeT     = use(OnnxTensor.createTensor(onnxEnv, Array(encoded.qtype.toLong)))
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
     *  @param tokenizer The Julia tokenizer.
     *  @param request   The original typed decision request.
     *  @param ordered   Options in canonical decision order (noul pre-sorted false-first).
     *  @return Per-option probabilities in `ordered` order, and the truncation flag.
     */
    override def decide(tokenizer: HuggingFaceTokenizer, request: DecisionRequest, ordered: List[DecisionOption]): (Array[Double], Boolean) =
    {
        val encoded = encode(tokenizer, request.state, request.question, ordered.map(_.description), request.kind)
        val logits  = infer(encoded)
        (softmax(logits.map(_.toDouble)), encoded.truncated)
    }

    /** Releases the ONNX session. */
    override def close(): Unit = session.close()
}
