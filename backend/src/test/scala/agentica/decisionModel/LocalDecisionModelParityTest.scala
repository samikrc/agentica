package agentica.decisionModel

import agentica.platform.AppDirs
import java.nio.file.{Files, Path}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scala.util.Using

/**
 *  Parity tests for the local (embedded ONNX) decision models against their Python
 *  reference fixtures.
 *
 *  Hosted models are deliberately not covered here: parity compares our port against the
 *  vendor's own reference outputs, and a hosted model *is* the vendor runtime — there is
 *  no independent reference to compare it against. Hosted quality comparisons run through
 *  `DecisionBakeoffMain`, which also treats these fixtures as a reference-distribution
 *  benchmark for other models.
 *
 *  Two fixture shapes are covered, because the two profile families expose different
 *  stable intermediates:
 *
 *    - **Distribution fixtures** (`parity-decima*.json`) record reference probabilities
 *      per option; the end-to-end `decide` path must reproduce them within tolerance.
 *    - **Internal fixtures** (`parity-cases.json`) record reference token ids, marker
 *      positions, question type, truncation flag and raw logits; each layer is asserted,
 *      plus winner agreement on the end-to-end path.
 *
 *  Every test cancels when its model artifacts are absent, keeping CI green on machines
 *  without the model folders.
 */
class LocalDecisionModelParityTest extends AnyFunSuite with BeforeAndAfterAll
{

    /**
     *  A decima-family model folder and its committed distribution fixtures.
     *  @param folder     Model folder under `AppDirs.modelsDir`.
     *  @param fixtures   Classpath resource holding reference probabilities.
     *  @param tolerance  Maximum absolute probability difference tolerated per option.
     */
    private case class DistributionModel(folder: String, fixtures: String, tolerance: Double)

    /**
     *  A Julia-family model folder and its committed internal fixtures.
     *  @param folder    Model folder under `AppDirs.modelsDir`.
     *  @param fixtures  Classpath resource holding token ids, markers, qtype and logits.
     *  @param modelId   Expected model identifier reported by the loaded model.
     */
    private case class InternalModel(folder: String, fixtures: String, modelId: String)

    /** Decima-family models sharing the late-interaction contract, one fixture set each. */
    private val distributionModels: List[DistributionModel] = List(
        DistributionModel("decima-small-int8",      "decisionModel/parity-decima.json",            0.02),
        DistributionModel("decima-base-clean-int8", "decisionModel/parity-decima-base-clean.json", 0.02),
        DistributionModel("decima-base-int8",       "decisionModel/parity-decima-base.json",       0.02)
    )

    /** Julia-family models; one entry today, kept as a list so new folders are a one-line addition. */
    private val internalModels: List[InternalModel] = List(
        InternalModel("julia-1.5-onnx", "decisionModel/parity-cases.json", "julia-1.5")
    )

    /** Distribution fixture: a case plus the vendor's reference probabilities. */
    private case class DistributionFixture(
        name:          String,
        state:         String,
        question:      String,
        kind:          String,
        choices:       List[String],
        probabilities: Array[Double]
    )

    /** Internal fixture: serialization inputs plus the vendor's intermediate and final outputs. */
    private case class InternalFixture(
        name:      String,
        stateText: String,
        question:  String,
        qtypeName: String,
        options:   List[String],
        ids:       Array[Long],
        markers:   Array[Long],
        qtype:     Int,
        truncated: Boolean,
        logits:    Array[Double]
    )

    /** Models loaded once for the internal-fixture tests. */
    private val loadedInternal = scala.collection.mutable.Map[String, InternalDecisionModel]()

    override def beforeAll(): Unit =
    {
        for (spec <- internalModels if artifactsPresent(spec.folder, List("model.onnx", "tokenizer.json", "model.json")))
        {
            loadedInternal(spec.folder) = InternalDecisionModel.load(AppDirs.modelsDir.resolve(spec.folder))
        }
    }

    override def afterAll(): Unit =
    {
        loadedInternal.values.foreach(_.close())
    }

    /**
     *  Checks whether a model folder holds the artifacts a parity run needs.
     *  @param folder    Model folder under `AppDirs.modelsDir`.
     *  @param required  File names that must exist in the folder.
     *  @return True when every required artifact is present.
     */
    private def artifactsPresent(folder: String, required: List[String]): Boolean =
    {
        val dir = AppDirs.modelsDir.resolve(folder)
        required.forall(name => Files.exists(dir.resolve(name)))
    }

    /**
     *  Maps a fixture kind string to the decision kind.
     *  @param kind Fixture kind string (`choice`/`choose`, `noul`/`verify`, `score`).
     *  @return The matching [[DecisionKind]].
     */
    private def kindOf(kind: String): DecisionKind = kind match
    {
        case "choice" | "choose" => DecisionKind.Choice
        case "noul" | "verify"   => DecisionKind.NoUl
        case "score"             => DecisionKind.Score
    }

    /**
     *  Builds the decision request for a fixture, using the same option-id convention as
     *  the benchmark harnesses.
     *  @param kind     Fixture kind string.
     *  @param state    Decision state.
     *  @param question Typed question.
     *  @param options  Option descriptions in fixture order.
     *  @return The request plus its option ids in the same order.
     */
    private def requestOf(kind: String, state: String, question: String, options: List[String]): (DecisionRequest, List[String]) =
    {
        val decisionKind = kindOf(kind)
        val ids = if (decisionKind == DecisionKind.NoUl) List("false", "true") else options.indices.map(i => s"opt$i").toList
        (DecisionRequest(decisionKind, state, question, ids.zip(options).map((id, d) => DecisionOption(id, d))), ids)
    }

    /**
     *  Asserts the invariants every decision result must satisfy regardless of profile.
     *  @param name   Fixture name, for messages.
     *  @param kind   Fixture kind string.
     *  @param result Decision result under test.
     *  @param ids    Option ids in expected order.
     */
    private def assertCommonInvariants(name: String, kind: String, result: DecisionResult, ids: List[String]): Unit =
    {
        val sum = result.probabilities.values.sum
        assert(math.abs(sum - 1.0) < 1e-6, s"$name: probabilities sum to $sum")
        assert(result.probabilities.keys.toList == ids, s"$name: probability keys not in option order")
        if (kindOf(kind) == DecisionKind.Score)
        {
            assert(result.expectedLevel.isDefined, s"$name: score kind must carry expectedLevel")
        }
    }

    /**
     *  Reads a distribution fixture set.
     *  @param resource Classpath resource path.
     *  @return Fixtures in file order.
     */
    private def distributionFixtures(resource: String): List[DistributionFixture] =
    {
        val json = ujson.read(scala.io.Source.fromResource(resource).mkString)
        json("fixtures").arr.map { f =>
            DistributionFixture(
                name          = f("name").str,
                state         = f("state").str,
                question      = f("question").str,
                kind          = f("kind").str,
                choices       = f("choices").arr.map(_.str).toList,
                probabilities = f("probabilities").arr.map(_.num).toArray
            )
        }.toList
    }

    /**
     *  Reads an internal fixture set.
     *  @param resource Classpath resource path.
     *  @return Fixtures in file order.
     */
    private def internalFixtures(resource: String): List[InternalFixture] =
    {
        val json = ujson.read(scala.io.Source.fromResource(resource).mkString)
        json("fixtures").arr.map { f =>
            InternalFixture(
                name      = f("name").str,
                stateText = f("stateText").str,
                question  = f("row")("question").str,
                qtypeName = f("row")("type").str,
                options   = f("row")("options").arr.map(_.str).toList,
                ids       = f("ids").arr.map(_.num.toLong).toArray,
                markers   = f("markers").arr.map(_.num.toLong).toArray,
                qtype     = f("qtype").num.toInt,
                truncated = f("truncated").bool,
                logits    = f("logits").arr.map(_.num).toArray
            )
        }.toList
    }

    for (spec <- distributionModels)
    {
        test(s"${spec.folder}: decide reproduces reference probabilities within tolerance across all kinds") {
            if (!artifactsPresent(spec.folder, List("encoder.onnx", "scorer.onnx", "decima.json", "model.json")))
            {
                cancel(s"model artifacts not present in ${AppDirs.modelsDir.resolve(spec.folder)}")
            }
            Using.resource(InternalDecisionModel.load(AppDirs.modelsDir.resolve(spec.folder))) { model =>
                for (f <- distributionFixtures(spec.fixtures))
                {
                    val (request, ids) = requestOf(f.kind, f.state, f.question, f.choices)
                    val result = model.decide(request)

                    assert(result.probabilities.size == f.probabilities.length, s"${f.name}: option count differs")
                    // NoUl reordering: our API serialises false-first regardless of input order;
                    // the fixture records reference order which is already false-first by construction.
                    val ours    = ids.map(result.probabilities).toArray
                    val maxDiff = ours.zip(f.probabilities).map((a, b) => math.abs(a - b)).max
                    assert(maxDiff < spec.tolerance, s"${f.name}: max probability diff $maxDiff exceeds tolerance ${spec.tolerance} (ours=${ours.mkString(",")} ref=${f.probabilities.mkString(",")})")
                    assertCommonInvariants(f.name, f.kind, result, ids)
                }
            }
        }
    }

    for (spec <- internalModels)
    {
        test(s"${spec.folder}: serialization reproduces reference token ids, markers, qtype and truncation exactly") {
            val model = loadedInternal.getOrElse(spec.folder, cancel(s"model artifacts not present in ${AppDirs.modelsDir.resolve(spec.folder)}"))
            val profile = model.profile.asInstanceOf[JuliaMarkerProfile]
            for (f <- internalFixtures(spec.fixtures))
            {
                val encoded = profile.encode(model.tokenizer, f.stateText, f.question, f.options, kindOf(f.qtypeName))
                assert(encoded.ids.toList == f.ids.toList, s"${f.name}: token ids differ")
                assert(encoded.markers.toList == f.markers.toList, s"${f.name}: marker positions differ")
                assert(encoded.qtype == f.qtype, s"${f.name}: qtype differs")
                assert(encoded.truncated == f.truncated, s"${f.name}: truncation flag differs")
            }
        }

        test(s"${spec.folder}: ONNX inference matches reference logits within fp tolerance") {
            val model = loadedInternal.getOrElse(spec.folder, cancel(s"model artifacts not present in ${AppDirs.modelsDir.resolve(spec.folder)}"))
            val profile = model.profile.asInstanceOf[JuliaMarkerProfile]
            for (f <- internalFixtures(spec.fixtures))
            {
                val logits = profile.infer(JuliaEncoded(f.ids, f.markers, f.qtype, truncated = false))
                assert(logits.length == f.logits.length, s"${f.name}: logit count differs")
                val maxDiff = logits.zip(f.logits).map((a, b) => math.abs(a.toDouble - b)).max
                assert(maxDiff < 1e-3, s"${f.name}: max logit diff $maxDiff exceeds tolerance")
            }
        }

        test(s"${spec.folder}: decide normalises probabilities and matches the reference winner") {
            val model = loadedInternal.getOrElse(spec.folder, cancel(s"model artifacts not present in ${AppDirs.modelsDir.resolve(spec.folder)}"))
            for (f <- internalFixtures(spec.fixtures).filterNot(_.truncated))
            {
                val (request, ids) = requestOf(f.qtypeName, f.stateText, f.question, f.options)
                val result = model.decide(request)
                assertCommonInvariants(f.name, f.qtypeName, result, ids)

                val referenceWinner = f.logits.zipWithIndex.maxBy(_._1)._2
                val margin = f.logits.sorted(Ordering[Double].reverse).take(2) match
                {
                    case Array(a, b) => a - b
                    case _           => Double.MaxValue
                }
                if (margin > 0.5)
                {
                    assert(result.winner == ids(referenceWinner), s"${f.name}: winner differs from reference argmax")
                }
                assert(result.latencyMs >= 0)
                assert(result.modelId == spec.modelId, s"${f.name}: modelId ${result.modelId} differs from ${spec.modelId}")
            }
        }
    }
}
