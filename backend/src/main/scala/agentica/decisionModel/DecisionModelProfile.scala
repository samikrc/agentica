package agentica.decisionModel

/**
 *  Implementation of one supported decision-model input/output contract — a
 *  "profile". Each profile knows how to serialise a typed decision request into
 *  tensors (`encode`), run its ONNX graph(s) (`infer`), and compose the two with
 *  its per-kind probability head (`decide`). Profiles are architectural families:
 *  any model artifact sharing the contract is a folder drop with zero code.
 *
 *  Implementations hold their own native sessions and configuration as constructor
 *  state and are thread-safe for inference; native memory is released by `close`.
 */
trait DecisionModelProfile extends AutoCloseable
{

    /** What this profile's serialisation produces; input to [[infer]]. */
    type Encoded

    /** What this profile's ONNX graph(s) return; input to the probability head. */
    type Raw

    /**
     *  Serialises one request into this profile's tensor inputs.
     *  @param tokenizer The model's HuggingFace tokenizer.
     *  @param state     Free-text decision state.
     *  @param question  The typed question.
     *  @param options   Option descriptions in canonical decision order.
     *  @param kind      The decision kind; the profile maps it to its own encoding needs.
     *  @return The serialised request in this profile's [[Encoded]] form.
     */
    def encode(tokenizer: ai.djl.huggingface.tokenizers.HuggingFaceTokenizer, state: String, question: String, options: List[String], kind: DecisionKind): Encoded

    /**
     *  Runs this profile's ONNX inference for one serialised request.
     *  @param encoded Output of [[encode]].
     *  @return Raw model outputs in this profile's [[Raw]] form.
     */
    def infer(encoded: Encoded): Raw

    /**
     *  Full decision pipeline: serialise, infer, apply the per-kind probability head.
     *  @param tokenizer The model's HuggingFace tokenizer.
     *  @param request   The original typed decision request.
     *  @param ordered   Options in canonical decision order (noul pre-sorted false-first).
     *  @return Per-option probabilities in `ordered` order, and the truncation flag.
     */
    def decide(tokenizer: ai.djl.huggingface.tokenizers.HuggingFaceTokenizer, request: DecisionRequest, ordered: List[DecisionOption]): (Array[Double], Boolean)

    /**
     *  Numerically stable softmax.
     *  @param logits Raw scores.
     *  @return Probabilities summing to 1.
     */
    protected def softmax(logits: Array[Double]): Array[Double] =
    {
        val peak = logits.max
        val weights = logits.map(x => math.exp(x - peak))
        val total = weights.sum
        weights.map(_ / total)
    }

    /**
     *  Numerically stable log-softmax.
     *  @param logits Raw scores.
     *  @return Log-probabilities whose exponentials sum to 1.
     */
    protected def logSoftmax(logits: Array[Double]): Array[Double] =
    {
        val peak = logits.max
        val shifted = logits.map(_ - peak)
        val logSum = math.log(shifted.map(math.exp).sum)
        shifted.map(_ - logSum)
    }

    /** The process-wide ONNX environment singleton. @return The shared ONNX Runtime environment. */
    protected def onnxEnv: ai.onnxruntime.OrtEnvironment = ai.onnxruntime.OrtEnvironment.getEnvironment
}
