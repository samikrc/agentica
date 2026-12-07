package agentica.decisionModel

import agentica.platform.AppDirs
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId}
import scala.util.Using

/**
 *  Config-driven decision-model bake-off: runs every configured provider over every
 *  configured corpus and writes accuracy/calibration/divergence/latency reports.
 *
 *  Configuration lives in `decision-config.json` (see [[DecisionConfig]]); the only CLI
 *  flag is `--dry-run`. `providers` supply local ONNX folders and hosted endpoints alike,
 *  so a local model and a hosted model are compared on identical inputs through the same
 *  [[Decider]] contract. `providers[].limit` caps cases for cheap hosted runs and
 *  `providers[].skip` keeps an entry configured without running it.
 *
 *  ## Corpus formats
 *
 *    - `{"cases": [...]}` — gold-labelled cases: `name`, `family`, `kind`
 *      (`choice`/`noul`/`score`), `state`, `question`, `options`, `expected`.
 *    - `{"fixtures": [...]}` — parity fixtures: `name`, `state`, `question`, `kind`
 *      (`choose`/`verify`/`score`), `choices`, `probabilities`. The expected label is the
 *      argmax of the reference distribution, and the full reference distribution is kept
 *      so divergence (mean |Δp| and KL) can be reported.
 *
 *  Parity fixtures are decima's own reference outputs, so decima-family models will look
 *  closest by construction. The useful signal there is *relative divergence* of other
 *  models from that reference, not accuracy per se.
 *
 *  ## Outputs
 *
 *  Under `AppDirs.dataDir/decision-bakeoff/<run-ts>/`: one `<label>-<corpus>.md` and
 *  `.json` per provider/corpus pair plus `summary.md`.
 *
 *  ## Run
 *
 *  From backend/:
 *  {{{
 *    mvn test-compile exec:exec -Dexec.classpathScope=test \
 *      -Dexec.args="-classpath %classpath agentica.decisionModel.DecisionBakeoffMain [--dry-run]"
 *  }}}
 */
object DecisionBakeoffMain
{

    /** Timestamped output root for bake-off runs. */
    private val OutputRoot: Path = AppDirs.dataDir.resolve("decision-bakeoff")

    /**
     *  One corpus case, optionally carrying a reference distribution.
     *  @param name         Stable case name used in failure listings.
     *  @param family       Family label for per-family accuracy.
     *  @param kind         Decision kind string.
     *  @param state        Decision state.
     *  @param question     Typed question.
     *  @param options      Option descriptions in rubric order.
     *  @param expected     Zero-based index of the gold option.
     *  @param referenceProbs Reference distribution aligned to option order, when the corpus provides one.
     */
    private case class CorpusCase(
        name:           String,
        family:         String,
        kind:           String,
        state:          String,
        question:       String,
        options:        List[String],
        expected:       Int,
        referenceProbs: Option[Array[Double]]
    )

    /**
     *  One provider/corpus outcome.
     *  @param label       Provider label.
     *  @param corpus      Corpus path.
     *  @param correct     Cases whose predicted option matched the gold option.
     *  @param total       Cases scored.
     *  @param meanPGold   Mean probability assigned to the gold option.
     *  @param meanAbsDiff Mean absolute probability difference from the reference distribution, when present.
     *  @param kl          Mean KL(reference || ours), when present.
     *  @param flips       Choice cases permutation-tested.
     *  @param flipped     Permutation trials whose prediction changed.
     *  @param truncations Cases whose state exceeded the token budget.
     *  @param latencies   Per-case latencies in milliseconds.
     *  @param perFamily   Correct/total keyed by family.
     *  @param failures    Human-readable failure lines.
     */
    private case class CorpusReport(
        label:       String,
        corpus:      String,
        correct:     Int,
        total:       Int,
        meanPGold:   Double,
        meanAbsDiff: Option[Double],
        kl:          Option[Double],
        flips:       Int,
        flipped:     Int,
        truncations: Int,
        latencies:   Vector[Long],
        perFamily:   Map[String, (Int, Int)],
        failures:    List[String]
    )

    /**
     *  Runs the configured providers over the configured corpora and writes the reports.
     *  @param args Only `--dry-run` is accepted.
     */
    def main(args: Array[String]): Unit =
    {
        val dryRun = args.toList match
        {
            case Nil                => false
            case "--dry-run" :: Nil => true
            case other              => throw new IllegalArgumentException(s"unknown arguments: $other (only --dry-run is supported)")
        }
        val config  = DecisionConfig.load()
        require(config.corpora.nonEmpty, "decision config must define at least one corpus")
        val corpora = config.corpora.map(path => (path, loadCorpus(path)))
        corpora.foreach { case (path, cases) => println(s"corpus: $path — ${cases.size} cases") }

        if (dryRun)
        {
            printDryRun(config, corpora)
            return
        }

        val runDir = OutputRoot.resolve(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(Instant.now().atZone(ZoneId.systemDefault())))
        Files.createDirectories(runDir)
        writeConfigSnapshot(runDir.resolve("config.json"))

        val reports = scala.collection.mutable.ArrayBuffer[CorpusReport]()
        for (provider <- config.providers if !provider.skip)
        {
            println(s"--- provider ${provider.label} (${provider.engine}) ---")
            Using.resource(provider.open()) { decider =>
                if (provider.engine == "local")
                {
                    corpora.headOption.foreach { case (_, cases) => cases.headOption.foreach(c => (1 to 2).foreach(_ => decider.decide(requestOf(c, c.options.indices.toVector)))) }
                }
                for ((path, cases) <- corpora)
                {
                    val capped = provider.limit.map(cases.take).getOrElse(cases)
                    val report = runCorpus(provider, decider, path, capped)
                    reports += report
                    writeReport(runDir.resolve(s"${provider.label}-${corpusStem(path)}.md"), report)
                    writeJson(runDir.resolve(s"${provider.label}-${corpusStem(path)}.json"), report)
                    println(f"  ${corpusStem(path)}%-28s accuracy ${report.correct}/${report.total}  mean-p(gold) ${report.meanPGold}%.3f  p50 ${percentile(report.latencies, 0.5)}ms  trunc ${report.truncations}")
                }
            }
        }
        writeSummary(runDir.resolve("summary.md"), reports.toList)
        println(s"run directory: $runDir")
    }

    /**
     *  Prints one request payload per provider/corpus, without sending anything.
     *  @param config  Loaded configuration.
     *  @param corpora Loaded corpora.
     */
    private def printDryRun(config: DecisionConfig, corpora: List[(String, List[CorpusCase])]): Unit =
    {
        for (provider <- config.providers if !provider.skip)
        {
            println(s"=== provider ${provider.label} (${provider.engine}) ===")
            Using.resource(provider.open()) { decider =>
                for ((path, cases) <- corpora; first <- cases.headOption)
                {
                    val request = requestOf(first, first.options.indices.toVector)
                    val body = decider match
                    {
                        case h: HostedDecisionModel => h.payloadFor(request)
                        case _ => ujson.write(ujson.Obj(
                            "kind"     -> first.kind,
                            "state"    -> request.state,
                            "question" -> request.question,
                            "options"  -> ujson.Arr(request.options.map(o => ujson.Obj("id" -> o.id, "description" -> o.description))*)
                        ), indent = 2)
                    }
                    println(s"--- ${corpusStem(path)} / ${first.name} ---")
                    println(body)
                }
            }
        }
        println("dry run: no decisions executed")
    }

    /**
     *  Loads a corpus from a filesystem path or classpath resource, supporting both the
     *  gold-labelled `cases` format and the `fixtures` parity format.
     *  @param resourcePath Filesystem path or classpath resource path.
     *  @return Corpus cases in file order.
     *  @throws IllegalArgumentException when the document contains neither shape.
     */
    private def loadCorpus(resourcePath: String): List[CorpusCase] =
    {
        val asFile = Path.of(resourcePath)
        val text   = if (Files.exists(asFile)) Files.readString(asFile, StandardCharsets.UTF_8) else scala.io.Source.fromResource(resourcePath).mkString
        val json   = ujson.read(text)
        if (json.obj.contains("cases"))
        {
            json("cases").arr.map { c =>
                CorpusCase(
                    name           = c("name").str,
                    family         = c.obj.get("family").filter(_ != ujson.Null).map(_.str).getOrElse("uncategorised"),
                    kind           = c("kind").str,
                    state          = c("state").str,
                    question       = c("question").str,
                    options        = c("options").arr.map(_.str).toList,
                    expected       = c("expected").num.toInt,
                    referenceProbs = None
                )
            }.toList
        }
        else if (json.obj.contains("fixtures"))
        {
            json("fixtures").arr.map { f =>
                val probs = f("probabilities").arr.map(_.num).toArray
                CorpusCase(
                    name           = f("name").str,
                    family         = f.obj.get("family").filter(_ != ujson.Null).map(_.str).getOrElse("parity"),
                    kind           = f("kind").str,
                    state          = f("state").str,
                    question       = f("question").str,
                    options        = f("choices").arr.map(_.str).toList,
                    expected       = probs.indices.maxBy(probs),
                    referenceProbs = Some(probs)
                )
            }.toList
        }
        else
        {
            throw new IllegalArgumentException(s"corpus $resourcePath has neither 'cases' nor 'fixtures'")
        }
    }

    /**
     *  Maps a corpus kind string to the decision kind.
     *  @param kind Corpus kind string (`choice`/`choose`, `noul`/`verify`, `score`).
     *  @return The matching [[DecisionKind]].
     *  @throws MatchError when the kind string is unknown.
     */
    private def kindOf(kind: String): DecisionKind = kind match
    {
        case "choice" | "choose" => DecisionKind.Choice
        case "noul" | "verify"   => DecisionKind.NoUl
        case "score"             => DecisionKind.Score
    }

    /**
     *  Option ids for a case in original order.
     *  @param c Corpus case.
     *  @return Option ids indexed by original option position.
     */
    private def optionIds(c: CorpusCase): Vector[String] =
        if (kindOf(c.kind) == DecisionKind.NoUl) Vector("false", "true") else c.options.indices.map(i => s"opt$i").toVector

    /**
     *  Builds a decision request for a case under an option permutation.
     *  @param c           Corpus case.
     *  @param permutation Original option indices in presentation order.
     *  @return The decision request.
     */
    private def requestOf(c: CorpusCase, permutation: Vector[Int]): DecisionRequest =
    {
        val ids     = optionIds(c)
        val options = permutation.map(i => DecisionOption(ids(i), c.options(i))).toList
        DecisionRequest(kindOf(c.kind), c.state, c.question, options)
    }

    /**
     *  Scores one corpus under one provider.
     *  @param provider Provider configuration.
     *  @param decider  Opened decider.
     *  @param path     Corpus path, for reporting.
     *  @param cases    Corpus cases (already capped by the provider limit).
     *  @return The corpus report.
     */
    private def runCorpus(provider: DecisionProvider, decider: Decider, path: String, cases: List[CorpusCase]): CorpusReport =
    {
        var correct     = 0
        var pGoldSum    = 0.0
        var flips       = 0
        var flipped     = 0
        var truncations = 0
        val latencies   = scala.collection.mutable.ArrayBuffer[Long]()
        val familyHits  = scala.collection.mutable.Map[String, (Int, Int)]().withDefaultValue((0, 0))
        val failures    = scala.collection.mutable.ArrayBuffer[String]()
        val diffs       = scala.collection.mutable.ArrayBuffer[Double]()
        val kls         = scala.collection.mutable.ArrayBuffer[Double]()

        for (c <- cases)
        {
            val identity = c.options.indices.toVector
            val result   = decider.decide(requestOf(c, identity))
            latencies += result.latencyMs
            if (result.truncated) truncations += 1
            val ids = optionIds(c)
            pGoldSum += result.probabilities.getOrElse(ids(c.expected), 0.0)
            val predicted = ids.indexOf(result.winner)
            val hit = predicted == c.expected
            if (hit) correct += 1
            else failures += s"${c.family}/${c.name}: expected=${c.expected} predicted=$predicted probs=${result.probabilities.map((k, v) => f"$k=$v%.2f").mkString(" ")}"
            val (h, t) = familyHits(c.family)
            familyHits(c.family) = (h + (if (hit) 1 else 0), t + 1)

            for (ref <- c.referenceProbs)
            {
                val ours = ids.map(id => result.probabilities.getOrElse(id, 0.0)).toArray
                diffs += ours.zip(ref).map((a, b) => math.abs(a - b)).sum / ref.length
                kls += ours.zip(ref).map { case (p, q) =>
                    val pp = math.max(p, 1e-9)
                    pp * math.log(pp / math.max(q, 1e-9))
                }.sum
            }

            // order-stability: local engines only, to avoid doubling hosted spend
            if (kindOf(c.kind) == DecisionKind.Choice && provider.engine == "local")
            {
                flips += 1
                val rotated = Vector(identity.last) ++ identity.dropRight(1)
                val permuted = decider.decide(requestOf(c, rotated))
                if (ids.indexOf(permuted.winner) != predicted) flipped += 1
            }
        }
        CorpusReport(
            label       = provider.label,
            corpus      = path,
            correct     = correct,
            total       = cases.size,
            meanPGold   = if (cases.isEmpty) 0.0 else pGoldSum / cases.size,
            meanAbsDiff = if (diffs.isEmpty) None else Some(diffs.sum / diffs.size),
            kl          = if (kls.isEmpty) None else Some(kls.sum / kls.size),
            flips       = flips,
            flipped     = flipped,
            truncations = truncations,
            latencies   = latencies.toVector,
            perFamily   = familyHits.toMap,
            failures    = failures.toList
        )
    }

    /**
     *  Nearest-rank percentile of latency samples.
     *  @param samples Latency samples in any order.
     *  @param p       Percentile fraction in `[0, 1]`.
     *  @return The percentile value in milliseconds.
     */
    private def percentile(samples: Vector[Long], p: Double): Long =
        if (samples.isEmpty) 0L else samples.sorted.apply(math.min(samples.size - 1, (p * samples.size).toInt))

    /**
     *  Corpus file stem used in output names.
     *  @param path Corpus path.
     *  @return File stem without extension.
     */
    private def corpusStem(path: String): String =
        path.split('/').last.stripSuffix(".json")

    /** Writes the configuration snapshot used for the run. @param path Output path. */
    private def writeConfigSnapshot(path: Path): Unit =
        Files.writeString(path, Files.readString(DecisionConfig.ConfigFile), StandardCharsets.UTF_8)

    /**
     *  Writes one provider/corpus markdown report.
     *  @param path   Output path.
     *  @param report Corpus report.
     */
    private def writeReport(path: Path, report: CorpusReport): Unit =
    {
        val sb = new StringBuilder
        sb.append(s"# Bake-off — ${report.label} on ${corpusStem(report.corpus)}\n\n")
        sb.append(f"| metric | value |\n|---|---|\n")
        sb.append(f"| accuracy | ${report.correct}/${report.total} (${100.0 * report.correct / math.max(1, report.total)}%.0f%%) |\n")
        sb.append(f"| mean p(gold) | ${report.meanPGold}%.3f |\n")
        report.meanAbsDiff.foreach(d => sb.append(f"| mean abs diff vs reference | $d%.3f |\n"))
        report.kl.foreach(k => sb.append(f"| mean KL(reference \\|\\| ours) | $k%.3f |\n"))
        sb.append(f"| order flips (choice, local only) | ${report.flipped}/${report.flips} |\n")
        sb.append(f"| latency p50 / p95 | ${percentile(report.latencies, 0.5)}ms / ${percentile(report.latencies, 0.95)}ms |\n")
        sb.append(f"| truncations | ${report.truncations} |\n\n")
        sb.append("## Per-family accuracy\n\n| family | correct/total |\n|---|---|\n")
        for ((family, (h, t)) <- report.perFamily.toList.sortBy(_._1)) sb.append(s"| $family | $h/$t |\n")
        sb.append("\n## Failures\n\n")
        if (report.failures.isEmpty) sb.append("(none)\n") else report.failures.foreach(f => sb.append(s"- $f\n"))
        Files.writeString(path, sb.toString, StandardCharsets.UTF_8)
    }

    /**
     *  Writes one provider/corpus machine-readable report.
     *  @param path   Output path.
     *  @param report Corpus report.
     */
    private def writeJson(path: Path, report: CorpusReport): Unit =
    {
        val json = ujson.Obj(
            "label"       -> report.label,
            "corpus"      -> report.corpus,
            "correct"     -> report.correct,
            "total"       -> report.total,
            "accuracy"    -> (if (report.total == 0) 0.0 else report.correct.toDouble / report.total),
            "meanPGold"   -> report.meanPGold,
            "meanAbsDiff" -> report.meanAbsDiff.map(ujson.Num(_)).getOrElse(ujson.Null),
            "kl"          -> report.kl.map(ujson.Num(_)).getOrElse(ujson.Null),
            "orderFlips"  -> report.flipped,
            "flipTrials"  -> report.flips,
            "truncations" -> report.truncations,
            "latencyP50"  -> ujson.Num(percentile(report.latencies, 0.5).toDouble),
            "latencyP95"  -> ujson.Num(percentile(report.latencies, 0.95).toDouble),
            "perFamily"   -> ujson.Obj.from(report.perFamily.toList.sortBy(_._1).map { case (f, (h, t)) => f -> ujson.Obj("correct" -> h, "total" -> t) }),
            "failures"    -> ujson.Arr(report.failures.map(ujson.Str(_))*)
        )
        Files.writeString(path, ujson.write(json, indent = 2), StandardCharsets.UTF_8)
    }

    /**
     *  Writes the cross-provider summary table.
     *  @param path    Output path.
     *  @param reports All corpus reports.
     */
    private def writeSummary(path: Path, reports: List[CorpusReport]): Unit =
    {
        val sb = new StringBuilder
        sb.append("# Decision-model bake-off summary\n\n")
        sb.append("| provider | corpus | accuracy | mean p(gold) | mean abs diff | mean KL | p50 | trunc |\n")
        sb.append("|---|---|---|---|---|---|---|---|\n")
        for (r <- reports)
        {
            sb.append(f"| ${r.label} | ${corpusStem(r.corpus)} | ${r.correct}/${r.total} | ${r.meanPGold}%.3f | ${r.meanAbsDiff.map(d => f"$d%.3f").getOrElse("-")} | ${r.kl.map(k => f"$k%.3f").getOrElse("-")} | ${percentile(r.latencies, 0.5)}ms | ${r.truncations} |\n")
        }
        Files.writeString(path, sb.toString, StandardCharsets.UTF_8)
    }
}
