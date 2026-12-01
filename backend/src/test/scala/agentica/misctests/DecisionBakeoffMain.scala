package agentica.misctests

import agentica.decisionModel.{DecisionKind, DecisionModel, DecisionOption, DecisionRequest}
import agentica.platform.AppDirs
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.immutable.ListMap
import scala.util.Using

/**
 *  Standalone bake-off: runs the decision-model corpus through every model folder
 *  named on the command line and writes an accuracy/latency/order-stability report.
 *
 *  Run from backend/ with:
 *    mvn test-compile exec:exec -Dexec.classpathScope=test \
 *      -Dexec.args="-classpath %classpath agentica.misctests.DecisionBakeoffMain julia-1.5-onnx decima-small-int8"
 */
object DecisionBakeoffMain
{

    private case class CorpusCase(name: String, family: String, kind: String, state: String, question: String, options: List[String], expected: Int)

    private case class ModelReport(
        modelId:    String,
        correct:    Int,
        total:      Int,
        flips:      Int,
        flipped:    Int,
        truncations: Int,
        latencies:  Vector[Long],
        perFamily:  Map[String, (Int, Int)],
        failures:   List[String]
    )

    /** Entry point; runs every named model folder over the corpus and writes reports. @param args Model folder names under AppDirs.modelsDir. */
    def main(args: Array[String]): Unit =
    {
        require(args.nonEmpty, "usage: DecisionBakeoffMain <model-folder>...")
        val cases = loadCorpus()
        println(s"corpus: ${cases.size} cases")

        val reports = args.toList.map(runModel(_, cases))
        val outDir  = AppDirs.dataDir.resolve("decision-bakeoff")
        Files.createDirectories(outDir)
        writeMarkdown(outDir.resolve("bakeoff-report.md"), reports)
        writeJson(outDir.resolve("bakeoff-report.json"), reports)
        println(s"report written to $outDir")
    }

    /** Reads the bake-off corpus from test resources. @return All corpus cases. */
    private def loadCorpus(): List[CorpusCase] =
    {
        val json = ujson.read(scala.io.Source.fromResource("decisionModel/corpus.json").mkString)
        json("cases").arr.map { c =>
            CorpusCase(
                c("name").str, c("family").str, c("kind").str, c("state").str,
                c("question").str, c("options").arr.map(_.str).toList, c("expected").num.toInt
            )
        }.toList
    }

    /** Maps a corpus kind string to the decision kind. @param kind Corpus kind string. @return The decision kind. */
    private def kindOf(kind: String): DecisionKind = kind match
    {
        case "choice" => DecisionKind.Choice
        case "noul"   => DecisionKind.NoUl
        case "score"  => DecisionKind.Score
    }

    /** Builds a decision request for a case under an option permutation. @param c Corpus case. @param permutation Original indices in presentation order. @return The request. */
    private def requestOf(c: CorpusCase, permutation: Vector[Int]): DecisionRequest =
    {
        val kind = kindOf(c.kind)
        val ids  = if (kind == DecisionKind.NoUl) Vector("false", "true") else c.options.indices.map(i => s"opt$i").toVector
        val options = permutation.map(i => DecisionOption(ids(i), c.options(i))).toList
        DecisionRequest(kind, c.state, c.question, options)
    }

    /** Maps the winning option id back to the original option index. @param c Corpus case. @param permutation Permutation the request used. @param winner Winning option id. @return Original option index. */
    private def predictedIndex(c: CorpusCase, permutation: Vector[Int], winner: String): Int =
    {
        val kind  = kindOf(c.kind)
        val ids   = if (kind == DecisionKind.NoUl) Vector("false", "true") else c.options.indices.map(i => s"opt$i").toVector
        ids.indexOf(winner)
    }

    /** Runs the corpus and permutation trials for one model. @param folder Model folder name. @param cases Corpus cases. @return The per-model report. */
    private def runModel(folder: String, cases: List[CorpusCase]): ModelReport =
    {
        val dir = AppDirs.modelsDir.resolve(folder)
        println(s"--- $folder ---")
        val loadStart = System.nanoTime()
        Using.resource(DecisionModel.load(dir)) { model =>
            val coldMs = (System.nanoTime() - loadStart) / 1000000
            println(s"cold load: ${coldMs}ms")
            // warmup
            val warmup = cases.head
            (1 to 2).foreach(_ => model.decide(requestOf(warmup, warmup.options.indices.toVector)))

            var correct    = 0
            var flips      = 0
            var flipped    = 0
            var truncations = 0
            val latencies  = scala.collection.mutable.ArrayBuffer[Long]()
            val familyHits = scala.collection.mutable.Map[String, (Int, Int)]().withDefaultValue((0, 0))
            val failures   = scala.collection.mutable.ArrayBuffer[String]()

            for (c <- cases)
            {
                val identity = c.options.indices.toVector
                val result   = model.decide(requestOf(c, identity))
                latencies += result.latencyMs
                if (result.truncated) truncations += 1
                val predicted = predictedIndex(c, identity, result.winner)
                val hit = predicted == c.expected
                if (hit) correct += 1
                else failures += s"${c.family}/${c.name}: expected=${c.expected} predicted=$predicted probs=${result.probabilities.map((k, v) => f"$k=$v%.2f").mkString(" ")}"
                val (h, t) = familyHits(c.family)
                familyHits(c.family) = (h + (if (hit) 1 else 0), t + 1)

                // order-stability: only meaningful for choice (noul is reordered internally, score rubric order is semantic)
                if (kindOf(c.kind) == DecisionKind.Choice)
                {
                    flips += 1
                    val rotated   = Vector(c.options.indices.toVector.last) ++ c.options.indices.toVector.dropRight(1)
                    val permuted  = model.decide(requestOf(c, rotated))
                    val predictedPermuted = predictedIndex(c, rotated, permuted.winner)
                    if (predictedPermuted != predicted) flipped += 1
                }
            }
            println(f"accuracy: $correct/${cases.size}  order-flips: $flipped/$flips  p50=${percentile(latencies.toVector, 0.5)}ms p95=${percentile(latencies.toVector, 0.95)}ms")
            ModelReport(model.modelId, correct, cases.size, flips, flipped, truncations, latencies.toVector, familyHits.toMap, failures.toList)
        }
    }

    /** Nearest-rank percentile of latencies. @param sorted Unsorted latency samples. @param p Percentile fraction. @return The percentile value in ms. */
    private def percentile(sorted: Vector[Long], p: Double): Long =
        sorted.sorted.apply(math.min(sorted.size - 1, (p * sorted.size).toInt))

    /** Writes the human-readable bake-off report. @param path Output path. @param reports Per-model reports. */
    private def writeMarkdown(path: Path, reports: List[ModelReport]): Unit =
    {
        val sb = new StringBuilder
        sb.append("# Decision-model bake-off\n\n")
        sb.append("| model | accuracy | order-flips (choice) | latency p50 | latency p95 | truncations |\n")
        sb.append("|---|---|---|---|---|---|\n")
        for (r <- reports)
        {
            sb.append(f"| ${r.modelId} | ${r.correct}/${r.total} (${100.0 * r.correct / r.total}%.0f%%) | ${r.flipped}/${r.flips} | ${percentile(r.latencies, 0.5)}ms | ${percentile(r.latencies, 0.95)}ms | ${r.truncations} |\n")
        }
        sb.append("\n## Per-family accuracy\n\n")
        sb.append("| model | family | correct/total |\n|---|---|---|\n")
        for (r <- reports; (family, (h, t)) <- r.perFamily.toList.sortBy(_._1))
        {
            sb.append(s"| ${r.modelId} | $family | $h/$t |\n")
        }
        sb.append("\n## Failures\n\n")
        for (r <- reports)
        {
            sb.append(s"### ${r.modelId}\n\n")
            if (r.failures.isEmpty) sb.append("(none)\n")
            else r.failures.foreach(f => sb.append(s"- $f\n"))
            sb.append("\n")
        }
        Files.writeString(path, sb.toString, StandardCharsets.UTF_8)
    }

    /** Writes the machine-readable bake-off report. @param path Output path. @param reports Per-model reports. */
    private def writeJson(path: Path, reports: List[ModelReport]): Unit =
    {
        val json = ujson.Obj("models" -> ujson.Arr(reports.map { r =>
            ujson.Obj(
                "modelId"     -> r.modelId,
                "accuracy"    -> r.correct.toDouble / r.total,
                "correct"     -> r.correct,
                "total"       -> r.total,
                "orderFlips"  -> r.flipped,
                "flipTrials"  -> r.flips,
                "truncations" -> r.truncations,
                "latencyP50"  -> percentile(r.latencies, 0.5),
                "latencyP95"  -> percentile(r.latencies, 0.95),
                "latencyMean" -> r.latencies.sum.toDouble / r.latencies.size,
                "perFamily"   -> ujson.Obj.from(r.perFamily.toList.sortBy(_._1).map { case (f, (h, t)) => f -> ujson.Obj("correct" -> h, "total" -> t) }),
                "failures"    -> ujson.Arr(r.failures.map(ujson.Str(_)): _*)
            )
        }: _*))
        Files.writeString(path, ujson.write(json, indent = 2), StandardCharsets.UTF_8)
    }
}
