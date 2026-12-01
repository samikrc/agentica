package agentica.decisionModel

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import ai.onnxruntime.{OrtEnvironment, OnnxTensor, OrtSession}
import java.nio.file.{Files, Path}
import scala.collection.immutable.ListMap
import scala.util.Using

/**
 *  Typed decision kinds mirroring the Jev/Julia System One API.
 *  `Choice` picks one of N free-text options; `Score` picks a level on an ordered
 *  rubric; `NoUl` is a yes/no truth judgment whose options are exactly `false`/`true`.
 */
enum DecisionKind
{
    case Choice, Score, NoUl
}

/**
 *  One candidate in a decision request.
 *  @param id          Caller-chosen stable identifier the probability is keyed by.
 *  @param description Free-text rendering the model actually reads.
 */
case class DecisionOption(id: String, description: String)

/**
 *  A single typed decision request.
 *  @param kind     Decision kind; determines how options and results are interpreted.
 *  @param state    Free text or caller-rendered JSON describing the situation.
 *  @param question The typed question to answer about the state.
 *  @param options  2–20 candidates. For [[DecisionKind.Score]] the list order IS the
 *                  rubric order (level 0 first). For [[DecisionKind.NoUl]] exactly two
 *                  options with ids `"false"` and `"true"` are required, in any input
 *                  order — the model contract serialises false-first internally.
 */
case class DecisionRequest(
    kind:     DecisionKind,
    state:    String,
    question: String,
    options:  List[DecisionOption]
)
{
    require(options.size >= 2 && options.size <= 20, "options must contain 2-20 entries")
    require(options.forall(o => o.id.nonEmpty && o.description.nonEmpty), "options need nonempty ids and descriptions")
    require(options.map(_.id).distinct.size == options.size, "option ids must be distinct")
    if (kind == DecisionKind.NoUl)
    {
        require(options.size == 2, "noul requires exactly two options")
        require(options.map(_.id).toSet == Set("false", "true"), "noul option ids must be \"false\" and \"true\"")
    }
}

/**
 *  Outcome of one decision.
 *  @param probabilities  Softmax distribution keyed by option id, in input option order; sums to 1.
 *  @param winner         Id of the highest-probability option.
 *  @param expectedLevel  For [[DecisionKind.Score]], the probability-weighted zero-based rubric level.
 *  @param truncated      Whether the state did not fit the model context and was cut off.
 *  @param modelId        Identifier of the model that produced the decision.
 *  @param latencyMs      Wall-clock inference time in milliseconds.
 */
case class DecisionResult(
    probabilities: ListMap[String, Double],
    winner:        String,
    expectedLevel: Option[Double],
    truncated:     Boolean,
    modelId:       String,
    latencyMs:     Long
)

/**
 *  In-process System One decision model: state + typed question + options in,
 *  calibrated probability distribution out, in a single ONNX forward pass.
 *
 *  Instances are loadable from a model folder containing `model.json` (profile
 *  descriptor), `model.onnx` (+ external data), and `tokenizer.json`. The public
 *  API is model-agnostic; internally each supported profile has its own explicit
 *  encoding/inference pipeline. Unknown profiles fail at load time.
 *
 *  Thread-safety: `decide` may be called concurrently; the tokenizer and the ONNX
 *  session are thread-safe for inference. Native memory is released by [[close]].
 */
class DecisionModel private (
    tokenizer:  HuggingFaceTokenizer,
    session:    OrtSession,
    env:        OrtEnvironment,
    maskId:     Long,
    clsId:      Long,
    sepId:      Long,
    maxLength:  Int,
    headLength: Int,
    val modelId: String
) extends AutoCloseable
{

    /**
     *  Runs one decision.
     *  @param request The typed decision request; see [[DecisionRequest]] for per-kind contracts.
     *  @return Probability distribution over the caller's option ids, plus metadata.
     */
    def decide(request: DecisionRequest): DecisionResult =
    {
        val startNs = System.nanoTime()
        val ordered = if (request.kind == DecisionKind.NoUl)
        {
            request.options.sortBy(o => if (o.id == "false") 0 else 1)
        }
        else
        {
            request.options
        }
        val qtype = request.kind match
        {
            case DecisionKind.Choice => 0
            case DecisionKind.Score  => 1
            case DecisionKind.NoUl   => 2
        }
        val qtypeName = request.kind match
        {
            case DecisionKind.Choice => "choice"
            case DecisionKind.Score  => "score"
            case DecisionKind.NoUl   => "noul"
        }
        val encoded = encode(request.state, request.question, ordered.map(_.description), qtype, qtypeName)
        val logits  = infer(encoded.ids, encoded.markers, encoded.qtype)
        val probs   = softmax(logits)
        val keyed   = ListMap.from(ordered.map(_.id).zip(probs))
        val winner  = keyed.maxBy(_._2)._1
        val expected = if (request.kind == DecisionKind.Score)
        {
            Some(probs.zipWithIndex.map((p, i) => p * i).sum)
        }
        else
        {
            None
        }
        DecisionResult(
            probabilities = keyed,
            winner        = winner,
            expectedLevel = expected,
            truncated     = encoded.truncated,
            modelId       = modelId,
            latencyMs     = (System.nanoTime() - startNs) / 1000000
        )
    }

    /** Releases the ONNX session and tokenizer native resources. */
    override def close(): Unit =
    {
        session.close()
        tokenizer.close()
    }

    // ─── Julia marker-profile encoding (mirrors julia15/encoding.py exactly) ───

    private[decisionModel] case class Encoded(ids: Array[Long], markers: Array[Long], qtype: Int, truncated: Boolean)

    private def encodeText(text: String): Array[Long] =
        tokenizer.encode(text.replace(DecisionModel.MaskToken, " "), false, false).getIds

    private[decisionModel] def encode(state: String, question: String, options: List[String], qtype: Int, qtypeName: String): Encoded =
    {
        val head      = encodeText(s"$qtypeName question: $question").map(_.toInt)
        val stateIds  = encodeText(state).map(_.toInt)
        val optionIds = options.map(x => encodeText(" " + x).map(_.toInt))

        var opts = optionIds.map(x => Array(maskId.toInt) ++ x.take(DecisionModel.MaxOptionTokens))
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

        Encoded(ids.map(_.toLong).toArray, markers.toArray, qtype, truncated)
    }

    private[decisionModel] def infer(ids: Array[Long], markers: Array[Long], qtype: Int): Array[Float] =
    {
        val length = ids.length
        val nOpts  = markers.length
        Using.Manager { use =>
            val inputIds = use(OnnxTensor.createTensor(env, Array(ids)))
            val attnMask = use(OnnxTensor.createTensor(env, Array(Array.fill(length)(1L))))
            val markerPos = use(OnnxTensor.createTensor(env, Array(markers)))
            val markerMask = use(OnnxTensor.createTensor(env, Array(Array.fill(nOpts)(true))))
            val qtypeT  = use(OnnxTensor.createTensor(env, Array(qtype.toLong)))
            val inputs  = java.util.Map.of(
                "input_ids", inputIds,
                "attention_mask", attnMask,
                "marker_pos", markerPos,
                "marker_mask", markerMask,
                "qtype", qtypeT
            )
            val result  = use(session.run(inputs))
            result.get("logits").orElseThrow().getValue.asInstanceOf[Array[Array[Float]]](0).take(nOpts)
        }.get
    }

    private def softmax(logits: Array[Float]): Array[Double] =
    {
        val peak = logits.max
        val weights = logits.map(x => math.exp((x - peak).toDouble))
        val total = weights.sum
        weights.map(_ / total)
    }
}

/**
 *  Loader for [[DecisionModel]] model folders.
 */
object DecisionModel
{
    /** Reserved marker token the Julia family places in front of every option. */
    private val MaskToken = "<mask>"

    /** Maximum tokens per option text, per the Julia training contract. */
    private val MaxOptionTokens = 48

    /**
     *  Loads a decision model from a model folder.
     *  @param dir Folder containing `model.json`, `model.onnx` (plus external data
     *             file) and `tokenizer.json`.
     *  @return A ready-to-use model instance.
     *  @throws IllegalArgumentException if the folder is missing artifacts or the profile is unsupported.
     */
    def load(dir: Path): DecisionModel =
    {
        val descriptorPath = dir.resolve("model.json")
        require(Files.exists(descriptorPath), s"model.json not found in $dir")
        val descriptor = ujson.read(Files.readString(descriptorPath))
        val profile   = descriptor("profile").str
        require(profile == "julia-marker", s"unsupported decision-model profile: $profile")
        val modelId   = descriptor("modelId").str
        val maxLength = descriptor("maxLength").num.toInt
        val headLength = descriptor("headLength").num.toInt

        val tokenizerPath = dir.resolve("tokenizer.json")
        require(Files.exists(tokenizerPath), s"tokenizer.json not found in $dir")
        val specialIds = specialTokenIds(tokenizerPath)

        // DJL picks a CUDA-flavoured native tokenizer library when a GPU is visible (WSL2
        // passthrough included), which then fails to load without a full CUDA runtime.
        // Decision models are CPU-only by design, so pin the CPU flavor unless the user
        // explicitly chose one.
        if (sys.props.get("RUST_FLAVOR").isEmpty && sys.env.get("RUST_FLAVOR").isEmpty)
        {
            System.setProperty("RUST_FLAVOR", "cpu")
        }
        // DJL enables truncation (LONGEST_FIRST at the model max length) by default;
        // the Julia serialization contract does its own budgeting and requires untruncated
        // token streams, so truncation must be disabled explicitly.
        val tokenizer = HuggingFaceTokenizer.newInstance(tokenizerPath, java.util.Map.of("truncation", "DO_NOT_TRUNCATE"))
        val env       = OrtEnvironment.getEnvironment
        val session   = env.createSession(dir.resolve("model.onnx").toString)
        new DecisionModel(
            tokenizer, session, env,
            maskId = specialIds(MaskToken),
            clsId = specialIds("<bos>"),
            sepId = specialIds("<eos>"),
            maxLength = maxLength,
            headLength = headLength,
            modelId = modelId
        )
    }

    /**
     *  Extracts special-token ids from a HuggingFace `tokenizer.json` `added_tokens` table.
     *  @param tokenizerPath Path to the tokenizer file.
     *  @return Token content string to vocabulary id.
     *  @throws IllegalArgumentException if any of `<mask>`, `<bos>`, `<eos>` is missing.
     */
    private def specialTokenIds(tokenizerPath: Path): Map[String, Long] =
    {
        val json  = ujson.read(Files.readString(tokenizerPath))
        val added = json("added_tokens").arr.map(t => t("content").str -> t("id").num.toLong).toMap
        val required = List(MaskToken, "<bos>", "<eos>")
        for (tok <- required)
        {
            require(added.contains(tok), s"tokenizer must define $tok")
        }
        added
    }
}
