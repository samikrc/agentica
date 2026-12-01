package agentica.decisionModel

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import ai.onnxruntime.{OrtEnvironment, OrtSession}
import java.nio.file.{Files, Path}
import scala.collection.immutable.ListMap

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
 *  probability distribution out. Instances load from a model folder containing
 *  `model.json` (profile descriptor) plus the profile's ONNX artifacts and tokenizer.
 *  The public API is model-agnostic; internally each supported profile has its own
 *  explicit encoding/inference pipeline in [[DecisionEncoding]]. Unknown profiles
 *  fail at load time.
 *
 *  Thread-safety: `decide` may be called concurrently; the tokenizer and the ONNX
 *  sessions are thread-safe for inference. Native memory is released by [[close]].
 */
class DecisionModel private (
    private[decisionModel] val tokenizer: HuggingFaceTokenizer,
    env:                                    OrtEnvironment,
    private[decisionModel] val runtime:     DecisionModel.ProfileRuntime,
    val modelId:                            String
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
        val (probs, truncated) = runtime match
        {
            case j: DecisionModel.JuliaRuntime  => DecisionEncoding.juliaDecide(this, j, request, ordered)
            case d: DecisionModel.DecimaRuntime => DecisionEncoding.decimaDecide(this, d, request, ordered)
        }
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
            truncated     = truncated,
            modelId       = modelId,
            latencyMs     = (System.nanoTime() - startNs) / 1000000
        )
    }

    /** Releases the ONNX session and tokenizer native resources. */
    override def close(): Unit =
    {
        runtime.close()
        tokenizer.close()
    }

    // ─── Test-visible hooks for the Julia parity suite ─────────────────────────

    /** Test-visible hook: serialises one request with the Julia marker layout. @param state Decision state. @param question Typed question. @param options Option descriptions. @param qtype Numeric question type. @param qtypeName Question type name. @return Token ids, marker positions, qtype and truncation flag. */
    private[decisionModel] def encode(state: String, question: String, options: List[String], qtype: Int, qtypeName: String): DecisionEncoding.Encoded =
        runtime match
        {
            case j: DecisionModel.JuliaRuntime => DecisionEncoding.encodeJulia(tokenizer, j, state, question, options, qtype, qtypeName)
            case _ => throw new UnsupportedOperationException("encode is a julia-profile hook")
        }

    /** Test-visible hook: runs the Julia ONNX graph. @param ids Token ids. @param markers Marker positions. @param qtype Numeric question type. @return Raw per-option logits. */
    private[decisionModel] def infer(ids: Array[Long], markers: Array[Long], qtype: Int): Array[Float] =
        runtime match
        {
            case j: DecisionModel.JuliaRuntime => DecisionEncoding.inferJulia(env, j.session, ids, markers, qtype)
            case _ => throw new UnsupportedOperationException("infer is a julia-profile hook")
        }
}

/**
 *  Loader for [[DecisionModel]] model folders, plus the per-profile runtime state.
 */
object DecisionModel
{
    /** Reserved marker token the Julia family places in front of every option. */
    private[decisionModel] val MaskToken = "<mask>"

    /** Maximum tokens per option text, per the Julia training contract. */
    private[decisionModel] val MaxOptionTokens = 48

    /** Per-profile native runtime state; every implementation is closeable. */
    private[decisionModel] sealed trait ProfileRuntime extends AutoCloseable

    /**
     *  Julia marker-profile runtime: one ONNX session plus special-token ids and budgets.
     *  @param session    The decision model session (`input_ids`, `attention_mask`,
     *                    `marker_pos`, `marker_mask`, `qtype` in, `logits` out).
     *  @param maskId     Vocabulary id of `<mask>`.
     *  @param clsId      Vocabulary id of `<bos>` (sequence opener).
     *  @param sepId      Vocabulary id of `<eos>` (segment separator).
     *  @param maxLength  Total sequence budget in tokens.
     *  @param headLength Question+options budget in tokens.
     */
    private[decisionModel] final case class JuliaRuntime(
        session:    OrtSession,
        maskId:     Long,
        clsId:      Long,
        sepId:      Long,
        maxLength:  Int,
        headLength: Int
    ) extends ProfileRuntime
    {
        override def close(): Unit = session.close()
    }

    /**
     *  Decima late-interaction runtime: separate encoder and scorer sessions plus
     *  the configuration and ordinal-head weights shipped in `decima.json`.
     */
    private[decisionModel] final case class DecimaRuntime(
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
    ) extends ProfileRuntime
    {
        override def close(): Unit =
        {
            encoderSession.close()
            scorerSession.close()
        }
    }

    /**
     *  Loads a decision model from a model folder.
     *  @param dir Folder containing `model.json` and the profile's artifacts.
     *  @return A ready-to-use model instance.
     *  @throws IllegalArgumentException if the folder is missing artifacts or the profile is unsupported.
     */
    def load(dir: Path): DecisionModel =
    {
        val descriptorPath = dir.resolve("model.json")
        require(Files.exists(descriptorPath), s"model.json not found in $dir")
        val descriptor = ujson.read(Files.readString(descriptorPath))
        val profile    = descriptor("profile").str
        val modelId    = descriptor("modelId").str

        // DJL picks a CUDA-flavoured native tokenizer library when a GPU is visible (WSL2
        // passthrough included), which then fails to load without a full CUDA runtime.
        // Decision models are CPU-only by design, so pin the CPU flavor unless the user
        // explicitly chose one.
        if (sys.props.get("RUST_FLAVOR").isEmpty && sys.env.get("RUST_FLAVOR").isEmpty)
        {
            System.setProperty("RUST_FLAVOR", "cpu")
        }
        val env = OrtEnvironment.getEnvironment
        profile match
        {
            case "julia-marker"           => loadJulia(dir, descriptor, modelId, env)
            case "decima-late-interaction" => loadDecima(dir, descriptor, modelId, env)
            case other                    => throw new IllegalArgumentException(s"unsupported decision-model profile: $other")
        }
    }

    /** Loads the Julia marker profile from a model folder. @param dir Model folder. @param descriptor Parsed model.json. @param modelId Model identifier. @param env ONNX environment. @return A ready model instance. */
    private def loadJulia(dir: Path, descriptor: ujson.Value, modelId: String, env: OrtEnvironment): DecisionModel =
    {
        val maxLength  = descriptor("maxLength").num.toInt
        val headLength = descriptor("headLength").num.toInt
        val tokenizerPath = dir.resolve("tokenizer.json")
        require(Files.exists(tokenizerPath), s"tokenizer.json not found in $dir")
        val specialIds = specialTokenIds(tokenizerPath)

        val tokenizer = newTokenizer(tokenizerPath)
        val session   = env.createSession(dir.resolve("model.onnx").toString)
        val runtime   = JuliaRuntime(
            session,
            maskId = specialIds(MaskToken),
            clsId = specialIds("<bos>"),
            sepId = specialIds("<eos>"),
            maxLength = maxLength,
            headLength = headLength
        )
        new DecisionModel(tokenizer, env, runtime, modelId)
    }

    /** Loads the decima late-interaction profile from a model folder. @param dir Model folder. @param descriptor Parsed model.json. @param modelId Model identifier. @param env ONNX environment. @return A ready model instance. */
    private def loadDecima(dir: Path, descriptor: ujson.Value, modelId: String, env: OrtEnvironment): DecisionModel =
    {
        val cfgPath = dir.resolve("decima.json")
        require(Files.exists(cfgPath), s"decima.json not found in $dir")
        val cfg = ujson.read(Files.readString(cfgPath))

        val tokenizerPath = dir.resolve("tokenizer").resolve("tokenizer.json")
        require(Files.exists(tokenizerPath), s"tokenizer/tokenizer.json not found in $dir")
        val specialIds = specialTokenIds(tokenizerPath)

        val ord = cfg("ordinal")
        val runtime = DecimaRuntime(
            encoderSession   = env.createSession(dir.resolve("encoder.onnx").toString),
            scorerSession    = env.createSession(dir.resolve("scorer.onnx").toString),
            padId            = specialIds.getOrElse("<pad>", 1L),
            temperature      = cfg("temperature").num,
            maxStateTokens   = cfg("max_state_tokens").num.toInt,
            maxChoiceTokens  = cfg("max_choice_tokens").num.toInt,
            questionInState  = cfg.obj.get("question_in_state").exists(_.bool),
            questionInChoice = cfg.obj.get("question_in_choices").forall(_.bool),
            choiceFit        = cfg.obj.get("choice_fit").exists(_.bool),
            statePrefix      = cfg.obj.get("state_prefix").map(_.str).getOrElse(""),
            choicePrefix     = cfg.obj.get("choice_prefix").map(_.str).getOrElse(""),
            ordGW            = ord("ord_g_w").arr.map(_.num).toArray,
            ordGB            = ord("ord_g_b").num,
            ordGapW          = ord("ord_gap_w").arr.map(_.num).toArray,
            ordGapB          = ord("ord_gap_b").num
        )
        new DecisionModel(newTokenizer(tokenizerPath), env, runtime, modelId)
    }

    /**
     *  Builds a tokenizer with truncation disabled: both profiles do their own
     *  budgeting and require untruncated token streams (DJL enables truncation by default).
     *  @param tokenizerPath Path to the HuggingFace `tokenizer.json`.
     *  @return The configured tokenizer instance.
     */
    private def newTokenizer(tokenizerPath: Path): HuggingFaceTokenizer =
        HuggingFaceTokenizer.newInstance(tokenizerPath, java.util.Map.of("truncation", "DO_NOT_TRUNCATE"))

    /**
     *  Extracts special-token ids from a HuggingFace `tokenizer.json` `added_tokens` table.
     *  @param tokenizerPath Path to the tokenizer file.
     *  @return Token content string to vocabulary id.
     *  @throws IllegalArgumentException if any required token is missing.
     */
    private def specialTokenIds(tokenizerPath: Path): Map[String, Long] =
    {
        val json  = ujson.read(Files.readString(tokenizerPath))
        val added = json("added_tokens").arr.map(t => t("content").str -> t("id").num.toLong).toMap
        added
    }
}
