package agentica.decisionModel

import agentica.platform.AppDirs
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.{Callable, Executors}
import scala.collection.immutable.ListMap
import scala.util.Using

/**
 *  Rendering-variant experiment over the frozen judge-backtest sample (AG-64).
 *
 *  ## Why
 *
 *  The baseline backtest (`DecisionJudgeBacktest`) showed 40% agreement with the
 *  qwen judge and 5/53 recall on qwen-partial cases: the decision model is
 *  systematically lenient, calling most partials "correct". Two competing
 *  explanations were left open:
 *
 *    1. capability ceiling — the model cannot represent the fine-grained
 *       completeness/hallucination boundary at all, and
 *    2. rubric-channel mismatch — the model never sees the judge's rules, so it
 *       applies its own lenient implicit rubric.
 *
 *  This experiment isolates the second by holding the dataset fixed (the frozen
 *  `sample.json` from the baseline run) and varying only how the decision is
 *  rendered. Every difference between variants is attributable to framing, not
 *  sampling. The model is deterministic, so repeat runs are identical.
 *
 *  ## Variants
 *
 *    - `baseline`      — state is the judge-ordered triple (question, reference,
 *                        candidate); options carry the rubric-compressed verdict
 *                        definitions. This is exactly what the baseline backtest ran.
 *    - `rubricInState` — the judge's non-procedural rules are prepended to the
 *                        state ("missing an essential fact is partial", "adding a
 *                        substantive unsupported claim is partial, not correct",
 *                        "contradicted central conclusion is wrong"). Tests whether
 *                        making the rubric visible changes behaviour. Procedural
 *                        rules (item counting, exact-value matching) are excluded:
 *                        they are instruction-shaped and cannot be represented this way.
 *    - `bareOptions`   — option descriptions reduced to the single words
 *                        wrong/partial/correct. Tests how much the compressed
 *                        rubric descriptions were contributing.
 *    - `answerFirst`   — candidate answer rendered before the reference answer.
 *                        Because truncation cuts the state tail, this variant
 *                        changes what survives truncation: in the baseline the
 *                        candidate answer is what gets cut, here it is protected.
 *
 *  ## Reading the results
 *
 *  The decisive metric is `partial recall` — of qwen-partial cases, how many the
 *  model also calls partial. `leniency` (qwen-partial called correct) is its
 *  complement and the failure mode being investigated. Also reported: overall
 *  agreement, agreement on the untruncated subset (isolates truncation effects),
 *  wrong recall, mean expected level per qwen class (monotonicity sanity bar),
 *  and truncation counts per variant — the rubric variant adds state tokens, so
 *  its truncation rate rises and the untruncated-subset column is the fair
 *  comparison against baseline.
 *
 *  Decision rule set before running: if `rubricInState` materially improves
 *  partial recall over baseline (and the improvement survives on the untruncated
 *  subset), the rubric channel matters and a rubric-tuned rendering is worth
 *  pursuing. If all variants are flat, the capability-ceiling reading wins and
 *  this model should not be promoted for score-3 eval judging.
 *
 *  ## Run
 *
 *  From backend/:
 *  {{{
 *    mvn test-compile exec:exec -Dexec.classpathScope=test \
 *      -Dexec.args="-classpath %classpath agentica.decisionModel.DecisionJudgeVariants [--model decima-base-clean-int8] [--sample <path>] [--out <dir>]"
 *  }}}
 */
object DecisionJudgeVariants
{

    /** Verdict ordering: rubric level 0 first, matching [[DecisionKind.Score]] semantics. */
    private val VerdictOrder = Vector("wrong", "partial", "correct")

    /** Compact rendering of the judge's non-procedural rules, used by `rubricInState`. */
    private val RubricRules =
        "Evaluation rules: an answer missing an essential fact is partial. " +
        "An answer adding a substantive unsupported claim is partial, not correct. " +
        "A contradicted central conclusion is wrong. " +
        "Ignore harmless elaboration and accept equivalent wording."

    /** The typed question shown to the model; constant across all variants. */
    private val DecisionQuestion =
        "Compare the candidate answer to the reference answer for the question. " +
        "Judge factual correctness and completeness by meaning, not exact wording. Which verdict applies?"

    /** Rubric-compressed verdict definitions used by every variant except `bareOptions`. */
    private val RubricOptions = List(
        DecisionOption("wrong",   "Wrong: the central conclusion is incorrect or contradicted, or the question is not answered."),
        DecisionOption("partial", "Partial: the central answer is correct, but an essential fact is missing or an additional substantive claim is unsupported or contradicted."),
        DecisionOption("correct", "Correct: all essential facts are satisfied, with no substantive unsupported or contradictory claims.")
    )

    /** Bare option descriptions used by `bareOptions`. */
    private val BareOptions = List(DecisionOption("wrong", "wrong"), DecisionOption("partial", "partial"), DecisionOption("correct", "correct"))

    /** Rendering variants; see the object Scaladoc for what each one isolates. */
    private enum Variant
    {
        case Baseline, RubricInState, BareOptions, AnswerFirst
    }

    /** One case from the frozen baseline sample. */
    private case class FrozenCase(id: String, document: String, question: String, reference: String, answer: String, qwenVerdict: String)

    /** One scored case under one variant. */
    private case class Scored(id: String, qwen: String, shadow: String, expectedLevel: Double, truncated: Boolean)

    /** Aggregate metrics for one variant. */
    private case class VariantMetrics(
        variant:            String,
        agreement:          (Int, Int),
        agreementUntrunc:   (Int, Int),
        partialRecall:      (Int, Int),
        leniency:           Int,
        wrongRecall:        (Int, Int),
        correctRecall:      (Int, Int),
        meanExpected:       Map[String, Double],
        truncations:        Int,
        confusion:          Map[(String, String), Int]
    )

    /** CLI configuration. */
    private case class Config(model: String, sample: Path, out: Path)

    /** Entry point; see the object Scaladoc for methodology. @param args `--model folder --sample path --out dir` (all optional). */
    def main(args: Array[String]): Unit =
    {
        val config = parseArgs(args.toList)
        val cases  = loadSample(config.sample)
        println(s"frozen sample: ${cases.size} cases from ${config.sample}")
        val byVerdict = cases.groupBy(_.qwenVerdict).view.mapValues(_.size).toMap
        println(s"qwen verdicts: $byVerdict")

        val allMetrics = Using.resource(DecisionModel.load(AppDirs.modelsDir.resolve(config.model))) { model =>
            // warmup: first inference pays tokenizer/session lazy-init costs
            (1 to 2).foreach(_ => model.decide(requestOf(Variant.Baseline, cases.head)))
            Variant.values.toList.map { variant =>
                println(s"--- ${variantName(variant)} ---")
                val start   = System.nanoTime()
                val scored  = scoreAll(model, variant, cases)
                val elapsed = (System.nanoTime() - start) / 1000000000
                val m       = metricsOf(variantName(variant), scored)
                println(f"  agreement ${m.agreement._1}/${m.agreement._2}  partial-recall ${m.partialRecall._1}/${m.partialRecall._2}  leniency ${m.leniency}  truncated ${m.truncations}  (${elapsed}s)")
                m
            }
        }

        Files.createDirectories(config.out)
        writeJson(config.out.resolve("variant-results.json"), allMetrics)
        writeReport(config.out.resolve("variant-report.md"), allMetrics, config, cases.size)
        println(s"variant artifacts written to ${config.out}")
    }

    /** Parses CLI arguments into a [[Config]]. @param args Raw CLI arguments. @return Configuration with defaults applied. */
    private def parseArgs(args: List[String]): Config =
    {
        def loop(rest: List[String], model: String, sample: Path, out: Path): Config = rest match
        {
            case "--model" :: m :: tail  => loop(tail, m, sample, out)
            case "--sample" :: p :: tail => loop(tail, model, Path.of(p), out)
            case "--out" :: p :: tail    => loop(tail, model, sample, Path.of(p))
            case Nil                     => Config(model, sample, out)
            case other                   => throw new IllegalArgumentException(s"bad arguments: $other")
        }
        val defaultOut = Path.of("src/test/resources/decisionModel/judge-backtest")
        loop(args, "decima-base-clean-int8", defaultOut.resolve("sample.json"), defaultOut)
    }

    /** Reads the frozen baseline sample. @param path Sample JSON path. @return Frozen cases in file order. */
    private def loadSample(path: Path): List[FrozenCase] =
    {
        def strOr(rec: ujson.Value, key: String): String =
            rec.obj.get(key).filter(_ != ujson.Null).map(_.str).getOrElse("")
        ujson.read(Files.readString(path))("cases").arr.map { rec =>
            FrozenCase(
                id          = strOr(rec, "id"),
                document    = strOr(rec, "document"),
                question    = strOr(rec, "question"),
                reference   = strOr(rec, "referenceAnswer"),
                answer      = strOr(rec, "actualAnswer"),
                qwenVerdict = strOr(rec, "qwenVerdict")
            )
        }.toList
    }

    /** Human-readable variant name used in reports. @param v Variant. @return Stable label. */
    private def variantName(v: Variant): String = v match
    {
        case Variant.Baseline      => "baseline"
        case Variant.RubricInState => "rubricInState"
        case Variant.BareOptions   => "bareOptions"
        case Variant.AnswerFirst   => "answerFirst"
    }

    /** Renders the decision state for a case under a variant. @param v Variant. @param c Case. @return State text. */
    private def stateOf(v: Variant, c: FrozenCase): String = v match
    {
        case Variant.Baseline | Variant.BareOptions =>
            s"Question: ${c.question}\nReference answer: ${c.reference}\nCandidate answer: ${c.answer}"
        case Variant.RubricInState =>
            s"$RubricRules\nQuestion: ${c.question}\nReference answer: ${c.reference}\nCandidate answer: ${c.answer}"
        case Variant.AnswerFirst =>
            s"Question: ${c.question}\nCandidate answer: ${c.answer}\nReference answer: ${c.reference}"
    }

    /** Builds the decision request for a case under a variant. @param v Variant. @param c Case. @return Decision request. */
    private def requestOf(v: Variant, c: FrozenCase): DecisionRequest =
        DecisionRequest(
            kind     = DecisionKind.Score,
            state    = stateOf(v, c),
            question = DecisionQuestion,
            options  = if (v == Variant.BareOptions) BareOptions else RubricOptions
        )

    /**
     *  Scores every case under one variant, four workers in parallel. [[DecisionModel.decide]]
     *  is thread-safe per its contract; ordering is preserved by collecting futures in
     *  submission order. Latency is not measured here because contention inflates it —
     *  the baseline backtest reports latency.
     *  @param model   Loaded decision model.
     *  @param variant Variant to run.
     *  @param cases   Frozen cases.
     *  @return Scored cases in input order.
     */
    private def scoreAll(model: DecisionModel, variant: Variant, cases: List[FrozenCase]): List[Scored] =
    {
        val pool = Executors.newFixedThreadPool(4)
        try
        {
            val futures = cases.map { c =>
                pool.submit(new Callable[Scored] {
                    def call(): Scored =
                    {
                        val result = model.decide(requestOf(variant, c))
                        Scored(c.id, c.qwenVerdict, result.winner, result.expectedLevel.getOrElse(0.0), result.truncated)
                    }
                })
            }
            futures.map(_.get())
        }
        finally pool.shutdown()
    }

    /** Computes aggregate metrics for one variant. @param name Variant label. @param scored Scored cases. @return Metrics bundle. */
    private def metricsOf(name: String, scored: List[Scored]): VariantMetrics =
    {
        val untrunc   = scored.filterNot(_.truncated)
        val confusion = scored.groupBy(s => (s.qwen, s.shadow)).view.mapValues(_.size).toMap
        def recall(v: String): (Int, Int) =
            (scored.count(s => s.qwen == v && s.shadow == v), scored.count(_.qwen == v))
        VariantMetrics(
            variant          = name,
            agreement        = (scored.count(s => s.qwen == s.shadow), scored.size),
            agreementUntrunc = (untrunc.count(s => s.qwen == s.shadow), untrunc.size),
            partialRecall    = recall("partial"),
            leniency         = scored.count(s => s.qwen == "partial" && s.shadow == "correct"),
            wrongRecall      = recall("wrong"),
            correctRecall    = recall("correct"),
            meanExpected     = VerdictOrder.map { v =>
                val group = scored.filter(_.qwen == v)
                v -> (if (group.isEmpty) 0.0 else group.map(_.expectedLevel).sum / group.size)
            }.toMap,
            truncations      = scored.count(_.truncated),
            confusion        = confusion
        )
    }

    /** Writes machine-readable per-variant results. @param path Output path. @param metrics Per-variant metrics. */
    private def writeJson(path: Path, metrics: List[VariantMetrics]): Unit =
    {
        val json = ujson.Obj("variants" -> ujson.Arr(metrics.map { m =>
            ujson.Obj(
                "variant"            -> m.variant,
                "agreement"          -> ujson.Obj("hits" -> m.agreement._1, "total" -> m.agreement._2),
                "agreementUntruncated" -> ujson.Obj("hits" -> m.agreementUntrunc._1, "total" -> m.agreementUntrunc._2),
                "partialRecall"      -> ujson.Obj("hits" -> m.partialRecall._1, "total" -> m.partialRecall._2),
                "leniency"           -> m.leniency,
                "wrongRecall"        -> ujson.Obj("hits" -> m.wrongRecall._1, "total" -> m.wrongRecall._2),
                "correctRecall"      -> ujson.Obj("hits" -> m.correctRecall._1, "total" -> m.correctRecall._2),
                "meanExpectedLevel"  -> ujson.Obj.from(m.meanExpected.toList.map((k, v) => k -> ujson.Num(v))),
                "truncations"        -> m.truncations,
                "confusion"          -> ujson.Obj.from(m.confusion.toList.map { case ((q, s), n) => s"$q->$s" -> ujson.Num(n) })
            )
        }: _*))
        Files.writeString(path, ujson.write(json, indent = 2), StandardCharsets.UTF_8)
    }

    /** Writes the human-readable variant report. @param path Output path. @param metrics Per-variant metrics. @param config Run configuration. @param caseCount Frozen sample size. */
    private def writeReport(path: Path, metrics: List[VariantMetrics], config: Config, caseCount: Int): Unit =
    {
        val sb = new StringBuilder
        sb.append("# Decision-judge rendering variants\n\n")
        sb.append(s"Model: `${config.model}` — frozen baseline sample, $caseCount cases. Same cases and same model in every variant; only the rendering changes.\n\n")
        sb.append("Methodology and the pre-registered decision rule: see the `DecisionJudgeVariants` Scaladoc.\n\n")
        sb.append("## Headline\n\n")
        sb.append("| variant | agreement | agreement (untruncated) | **partial recall** | leniency (partial→correct) | wrong recall | truncated |\n")
        sb.append("|---|---|---|---|---|---|---|\n")
        for (m <- metrics)
        {
            sb.append(f"| ${m.variant} | ${m.agreement._1}/${m.agreement._2} | ${m.agreementUntrunc._1}/${m.agreementUntrunc._2} | **${m.partialRecall._1}/${m.partialRecall._2}** | ${m.leniency} | ${m.wrongRecall._1}/${m.wrongRecall._2} | ${m.truncations} |\n")
        }
        sb.append("\n## Calibration sketch: mean expected level (0=wrong .. 2=correct) by qwen verdict\n\n")
        sb.append("| variant | wrong | partial | correct | monotone? |\n|---|---|---|---|---|\n")
        for (m <- metrics)
        {
            val w = m.meanExpected.getOrElse("wrong", 0.0)
            val p = m.meanExpected.getOrElse("partial", 0.0)
            val c = m.meanExpected.getOrElse("correct", 0.0)
            sb.append(f"| ${m.variant} | $w%.3f | $p%.3f | $c%.3f | ${if (w < p && p < c) "yes" else "NO"} |\n")
        }
        sb.append("\n## Confusion matrices (rows: qwen, columns: shadow)\n\n")
        for (m <- metrics)
        {
            sb.append(s"### ${m.variant}\n\n")
            sb.append("| | " + VerdictOrder.mkString(" | ") + " |\n|---|---|---|---|\n")
            for (qv <- VerdictOrder)
            {
                val row = VerdictOrder.map(sv => m.confusion.getOrElse((qv, sv), 0))
                sb.append(s"| **$qv** | ${row.mkString(" | ")} |\n")
            }
            sb.append("\n")
        }
        sb.append("## Reading\n\n")
        sb.append("The pre-registered rule: `rubricInState` materially beating `baseline` on partial recall — ")
        sb.append("and keeping the gain on the untruncated subset, since the rubric adds state tokens and raises truncation — ")
        sb.append("supports the rubric-channel explanation. Flat results across all variants support the capability-ceiling ")
        sb.append("reading. `bareOptions` measures how much the compressed verdict definitions contributed at all; ")
        sb.append("`answerFirst` measures whether truncating the candidate answer is what drives leniency.\n")
        Files.writeString(path, sb.toString, StandardCharsets.UTF_8)
    }
}
