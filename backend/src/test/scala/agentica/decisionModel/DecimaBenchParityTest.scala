package agentica.decisionModel

import agentica.platform.AppDirs
import java.nio.file.{Files, Path}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

/**
 *  Independent correctness test on gold-labeled items extracted from the vendor's
 *  own benchmark suites (amyrmahdy/decima `bench` REGISTRY: agnews, xnli, sst5 —
 *  public datasets with gold labels neither we nor the model vendor relabeled).
 *  Where the self-generated parity fixtures prove the Java pipeline is a faithful
 *  copy of the Python runtime, this suite proves the pipeline end-to-end produces
 *  semantically correct decisions on independent data: a broken tokenization,
 *  rendering or scoring step would collapse accuracy toward chance. The floors are
 *  conservative multiples of chance, not model-quality targets. Cancels when model
 *  artifacts are absent.
 */
class DecimaBenchParityTest extends AnyFunSuite with BeforeAndAfterAll
{

    private val modelDir: Path = AppDirs.modelsDir.resolve("decima-small-int8")
    private val artifactsPresent =
        Files.exists(modelDir.resolve("encoder.onnx")) &&
        Files.exists(modelDir.resolve("scorer.onnx")) &&
        Files.exists(modelDir.resolve("decima.json")) &&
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

    private case class Item(id: String, suite: String, kind: String, question: String, choices: List[String], state: String, gold: Int)

    private lazy val items: List[Item] =
    {
        val json = ujson.read(scala.io.Source.fromResource("decisionModel/vendor-decima-bench.json").mkString)
        json("cases").arr.map { f =>
            Item(
                f("name").str, f("family").str.stripPrefix("decima-bench/"), f("kind").str, f("question").str,
                f("options").arr.map(_.str).toList, f("state").str, f("expected").num.toInt
            )
        }.toList
    }

    test("accuracy on gold-labeled vendor bench items is far above chance per suite") {
        if (!artifactsPresent)
        {
            cancel(s"model artifacts not present in $modelDir")
        }
        // conservative floors: roughly 2x random chance for each suite's choice count
        val floors = Map("agnews/en" -> 0.50, "xnli/en" -> 0.50, "sst5/en" -> 0.40)
        for ((suite, suiteItems) <- items.groupBy(_.suite))
        {
            var correct = 0
            val misses  = scala.collection.mutable.ArrayBuffer[String]()
            for (item <- suiteItems)
            {
                val kind = item.kind match
                {
                    case "choice" => DecisionKind.Choice
                    case "noul"   => DecisionKind.NoUl
                    case "score"  => DecisionKind.Score
                }
                val ids = if (kind == DecisionKind.NoUl)
                {
                    List("false", "true")
                }
                else
                {
                    item.choices.indices.map(i => s"opt$i").toList
                }
                val request = DecisionRequest(kind, item.state, item.question, ids.zip(item.choices).map((id, d) => DecisionOption(id, d)))
                val result  = model.decide(request)
                val predicted = ids.indexOf(result.winner)
                if (predicted == item.gold)
                {
                    correct += 1
                }
                else
                {
                    misses += s"${item.id}: gold=${item.gold} predicted=$predicted"
                }
            }
            val accuracy = correct.toDouble / suiteItems.size
            val floor    = floors.getOrElse(suite, 0.5)
            info(s"$suite accuracy: $correct/${suiteItems.size} = ${(accuracy * 100).round}%; misses: ${misses.take(3).mkString("; ")}")
            assert(accuracy >= floor, f"$suite accuracy $accuracy%.2f below correctness floor $floor — implementation likely broken")
        }
    }
}
