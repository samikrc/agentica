package agentica.decisionModel

import agentica.platform.AppDirs
import java.nio.file.{Files, Path}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

/**
 *  Independent correctness test against the vendor's own committed fixture:
 *  `runtime/tests/fixtures/reference.json` in SupersonicLabs/Julia-1.5, converted
 *  by `src/main/python/onnx/convert_vendor_reference.py`. Unlike the self-generated
 *  parity fixtures, both the inputs and the expected logits here are vendor-produced,
 *  so this suite validates the whole Java pipeline against a source we do not control.
 *  Cancels when model artifacts are absent.
 */
class JuliaVendorReferenceTest extends AnyFunSuite with BeforeAndAfterAll
{

    private val modelDir: Path = AppDirs.modelsDir.resolve("julia-1.5-onnx")
    private val artifactsPresent =
        Files.exists(modelDir.resolve("model.onnx")) &&
        Files.exists(modelDir.resolve("tokenizer.json")) &&
        Files.exists(modelDir.resolve("model.json"))

    private var model: InternalDecisionModel = null

    override def beforeAll(): Unit =
    {
        if (artifactsPresent)
        {
            model = InternalDecisionModel.load(modelDir)
        }
    }

    override def afterAll(): Unit =
    {
        if (model != null)
        {
            model.close()
        }
    }

    private case class VendorRow(name: String, stateText: String, question: String, qtype: String, options: List[String], logits: Array[Double])

    private lazy val rows: List[VendorRow] =
    {
        val json = ujson.read(scala.io.Source.fromResource("decisionModel/vendor-julia-reference.json").mkString)
        json("fixtures").arr.map { f =>
            VendorRow(
                f("name").str, f("stateText").str, f("question").str, f("type").str,
                f("options").arr.map(_.str).toList, f("logits").arr.map(_.num).toArray
            )
        }.toList
    }

    /** Maps a vendor type string to the decision kind. @param qtype Vendor row type. @return The decision kind. */
    private def kindOf(qtype: String): DecisionKind = qtype match
    {
        case "choice" => DecisionKind.Choice
        case "score"  => DecisionKind.Score
        case "noul"   => DecisionKind.NoUl
    }

    test("Java inference reproduces vendor reference logits on vendor inputs") {
        if (!artifactsPresent)
        {
            cancel(s"model artifacts not present in $modelDir")
        }
        val profile = model.profile.asInstanceOf[JuliaMarkerProfile]
        for (f <- rows)
        {
            val encoded = profile.encode(model.tokenizer, f.stateText, f.question, f.options, kindOf(f.qtype))
            val logits  = profile.infer(encoded)
            assert(logits.length == f.logits.length, s"${f.name}: logit count differs (${logits.length} vs ${f.logits.length})")
            // vendor tolerates atol 2e-5 for torch batch-layout noise; ONNX-vs-PyTorch fp noise
            // measured at ~4e-4 on logits of magnitude ~25, hence 1e-3.
            val maxDiff = logits.zip(f.logits).map((a, b) => math.abs(a.toDouble - b)).max
            assert(maxDiff < 1e-3, s"${f.name}: max logit diff $maxDiff vs vendor reference exceeds tolerance (ours=${logits.mkString(",")} vendor=${f.logits.mkString(",")})")
        }
    }

    test("decide winners match vendor reference argmax on vendor inputs") {
        if (!artifactsPresent)
        {
            cancel(s"model artifacts not present in $modelDir")
        }
        for (f <- rows)
        {
            val kind = kindOf(f.qtype)
            val ids  = if (kind == DecisionKind.NoUl)
            {
                List("false", "true")
            }
            else
            {
                f.options.indices.map(i => s"opt$i").toList
            }
            val request = DecisionRequest(kind, f.stateText, f.question, ids.zip(f.options).map((id, d) => DecisionOption(id, d)))
            val result  = model.decide(request)
            val vendorWinner = f.logits.zipWithIndex.maxBy(_._1)._2
            assert(result.winner == ids(vendorWinner), s"${f.name}: winner ${result.winner} differs from vendor argmax ${ids(vendorWinner)}")
        }
    }
}
