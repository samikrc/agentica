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
 *    - `binaryStrict`  — two-way `noul` framing: "is the answer fully correct —
 *                        all essential facts satisfied, no substantive unsupported
 *                        claims?" True = correct, false = partial or wrong. This is
 *                        the natural eval gate: is the answer acceptable as-is?
 *    - `binaryLenient` — two-way `noul` framing: "is the answer fundamentally
 *                        wrong — central conclusion contradicted or unanswered?"
 *                        True = wrong, false = partial or correct. This is a
 *                        pre-filter: should a human look at this answer at all?
 *                        The two binary mappings differ in what a "true" costs,
 *                        so both are measured rather than choosing one.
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
 *  this model should not be promoted for score-3 eval judging. The binary
 *  variants answer a separate question — whether the model is usable as a narrow
 *  gate even though the three-way judgment fails — via target recall (deficient
 *  or wrong answers caught) and false alarms (the other class flagged).
 *
 *  Outputs are suffixed per model folder (`variant-report-<model>.md`,
 *  `variant-results-<model>.json`) so several models can be compared without
 *  overwriting each other.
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

    /** Binary strict framing: true = fully correct, false = partial or wrong. */
    private val BinaryStrictOptions = List(
        DecisionOption("false", "No: the answer is partial or wrong — an essential fact is missing or an additional substantive claim is unsupported."),
        DecisionOption("true",  "Yes: the answer is fully correct — all essential facts are satisfied with no substantive unsupported claims.")
    )

    /** Binary lenient framing: true = fundamentally wrong, false = partial or correct. */
    private val BinaryLenientOptions = List(
        DecisionOption("false", "No: the answer is not fundamentally wrong — the central conclusion is correct even if incomplete."),
        DecisionOption("true",  "Yes: the answer is fundamentally wrong — the central conclusion is incorrect or contradicted, or the question is not answered.")
    )

    /** Rendering variants; see the object Scaladoc for what each one isolates. */
    private enum Variant
    {
        case Baseline, RubricInState, BareOptions, AnswerFirst, BinaryStrict, BinaryLenient
    }

    /** One case from the frozen baseline sample. */
    private case class FrozenCase(id: String, document: String, question: String, reference: String, answer: String, qwenVerdict: String)

    /** One scored case under one variant. */
    private case class Scored(id: String, qwen: String, shadow: String, expectedLevel: Double, truncated: Boolean)

    /** Aggregate metrics for one variant. */
    private case class VariantMetrics(
        variant:            String,
        binary:             Boolean,
        agreement:          (Int, Int),
        agreementUntrunc:   (Int, Int),
        partialRecall:      (Int, Int),
        leniency:           Int,
        wrongRecall:        (Int, Int),
        correctRecall:      (Int, Int),
        meanExpected:       Map[String, Double],
        truncations:        Int,
        confusion:          Map[(String, String), Int],
        targetRecall:       (Int, Int),
        falseAlarms:        (Int, Int)
    )

    /** CLI configuration. `engine` selects the embedded model folder or the hosted Valar client. */
    private case class Config(
        model:       String,
        sample:      Path,
        out:         Path,
        engine:      String,
        endpoint:    Option[String],
        remoteModel: Option[String],
        dryRun:      Boolean,
        threads:     Int
    )

    /**
     *  Runs every variant over the frozen sample and writes the per-model reports.
     *  Methodology and the pre-registered decision rule: see the object Scaladoc.
     *  @param args `--model folder --sample path --out dir --engine local|hosted
     *              --endpoint url --remote-model id --dry-run --threads n` (all optional).
     */
    def main(args: Array[String]): Unit =
    {
        val config = parseArgs(args.toList)
        val cases  = loadSample(config.sample)
        println(s"frozen sample: ${cases.size} cases from ${config.sample}")
        val byVerdict = cases.groupBy(_.qwenVerdict).view.mapValues(_.size).toMap
        println(s"qwen verdicts: $byVerdict")

        val decider: Decider = config.engine match
        {
            case "local"           => DecisionModel.load(AppDirs.modelsDir.resolve(config.model))
            case "hosted" | "valar" => HostedDecisionModel.fromEnv(config.endpoint, config.remoteModel)
            case other              => throw new IllegalArgumentException(s"unknown engine '$other' — use local or hosted")
        }
        val label = if (config.engine == "local") config.model else config.remoteModel.getOrElse("valar-decision")

        if (config.dryRun)
        {
            for (variant <- Variant.values.toList)
            {
                val req = requestOf(variant, cases.head)
                val body = decider match
                {
                    case h: HostedDecisionModel => h.payloadFor(req)
                    case _                      => ujson.write(ujson.Obj(
                        "kind"     -> variantName(variant),
                        "state"    -> req.state,
                        "question" -> req.question,
                        "options"  -> ujson.Arr(req.options.map(o => ujson.Obj("id" -> o.id, "description" -> o.description)): _*)
                    ), indent = 2)
                }
                println(s"=== ${variantName(variant)} (case ${cases.head.id}) ===")
                println(body)
            }
            decider.close()
            println("dry run: no decisions executed")
            return
        }

        val allMetrics = Using.resource(decider) { model =>
            // warmup only for the local engine: hosted calls cost money and rate limit
            if (config.engine == "local") (1 to 2).foreach(_ => model.decide(requestOf(Variant.Baseline, cases.head)))
            Variant.values.toList.map { variant =>
                println(s"--- ${variantName(variant)} ---")
                val start   = System.nanoTime()
                val scored  = scoreAll(model, variant, cases, config.threads)
                val elapsed = (System.nanoTime() - start) / 1000000000
                val m       = metricsOf(variantName(variant), variant, scored)
                println(f"  agreement ${m.agreement._1}/${m.agreement._2}  partial-recall ${m.partialRecall._1}/${m.partialRecall._2}  leniency ${m.leniency}  truncated ${m.truncations}  (${elapsed}s)")
                m
            }
        }

        Files.createDirectories(config.out)
        val suffix = label.replaceAll("[^A-Za-z0-9._-]", "_")
        writeJson(config.out.resolve(s"variant-results-$suffix.json"), allMetrics)
        writeReport(config.out.resolve(s"variant-report-$suffix.md"), allMetrics, config.copy(model = label), cases.size)
        println(s"variant artifacts written to ${config.out} (suffix: $suffix)")
    }

    /**
     *  Parses CLI arguments into a [[Config]].
     *  @param args Raw CLI arguments: `--model`, `--sample`, `--out`, `--engine local|hosted`,
     *              `--endpoint <url>`, `--remote-model <id>`, `--dry-run`, `--threads <n>`.
     *  @return Configuration with defaults applied.
     */
    private def parseArgs(args: List[String]): Config =
    {
        def loop(rest: List[String], c: Config): Config = rest match
        {
            case "--model" :: m :: tail        => loop(tail, c.copy(model = m))
            case "--sample" :: p :: tail       => loop(tail, c.copy(sample = Path.of(p)))
            case "--out" :: p :: tail          => loop(tail, c.copy(out = Path.of(p)))
            case "--engine" :: e :: tail       => loop(tail, c.copy(engine = e))
            case "--endpoint" :: u :: tail     => loop(tail, c.copy(endpoint = Some(u)))
            case "--remote-model" :: m :: tail => loop(tail, c.copy(remoteModel = Some(m)))
            case "--dry-run" :: tail           => loop(tail, c.copy(dryRun = true))
            case "--threads" :: n :: tail      => loop(tail, c.copy(threads = n.toInt))
            case Nil                           => c
            case other                         => throw new IllegalArgumentException(s"bad arguments: $other")
        }
        val defaultOut = Path.of("src/test/resources/decisionModel/judge-backtest")
        loop(args, Config("decima-base-clean-int8", defaultOut.resolve("sample.json"), defaultOut, "local", None, None, dryRun = false, threads = 4))
    }

    /**
     *  Reads the frozen baseline sample written by the backtest.
     *  @param path Sample JSON path.
     *  @return Frozen cases in file order.
     */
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

    /**
     *  Human-readable variant name used in reports and file suffixes.
     *  @param v Variant.
     *  @return Stable lower-camel label.
     */
    private def variantName(v: Variant): String = v match
    {
        case Variant.Baseline      => "baseline"
        case Variant.RubricInState => "rubricInState"
        case Variant.BareOptions   => "bareOptions"
        case Variant.AnswerFirst   => "answerFirst"
        case Variant.BinaryStrict  => "binaryStrict"
        case Variant.BinaryLenient => "binaryLenient"
    }

    /**
     *  Whether a variant uses the two-way `noul` framing.
     *  @param v Variant.
     *  @return True for the binary variants.
     */
    private def isBinary(v: Variant): Boolean = v match
    {
        case Variant.BinaryStrict | Variant.BinaryLenient => true
        case _                                            => false
    }

    /**
     *  Renders the decision state for a case under a variant.
     *  @param v Variant.
     *  @param c Frozen case.
     *  @return State text sent to the model.
     */
    private def stateOf(v: Variant, c: FrozenCase): String = v match
    {
        case Variant.Baseline | Variant.BareOptions | Variant.BinaryStrict | Variant.BinaryLenient =>
            s"Question: ${c.question}\nReference answer: ${c.reference}\nCandidate answer: ${c.answer}"
        case Variant.RubricInState =>
            s"$RubricRules\nQuestion: ${c.question}\nReference answer: ${c.reference}\nCandidate answer: ${c.answer}"
        case Variant.AnswerFirst =>
            s"Question: ${c.question}\nCandidate answer: ${c.answer}\nReference answer: ${c.reference}"
    }

    /**
     *  Builds the decision request for a case under a variant.
     *  @param v Variant.
     *  @param c Frozen case.
     *  @return The [[DecisionRequest]] to score.
     */
    private def requestOf(v: Variant, c: FrozenCase): DecisionRequest = v match
    {
        case Variant.BinaryStrict =>
            DecisionRequest(
                kind     = DecisionKind.NoUl,
                state    = stateOf(v, c),
                question = "Is the candidate answer fully correct for the question — every essential fact satisfied, with no substantive unsupported or contradictory claims?",
                options  = BinaryStrictOptions
            )
        case Variant.BinaryLenient =>
            DecisionRequest(
                kind     = DecisionKind.NoUl,
                state    = stateOf(v, c),
                question = "Is the candidate answer fundamentally wrong for the question — the central conclusion incorrect or contradicted, or the question not answered?",
                options  = BinaryLenientOptions
            )
        case _ =>
            DecisionRequest(
                kind     = DecisionKind.Score,
                state    = stateOf(v, c),
                question = DecisionQuestion,
                options  = if (v == Variant.BareOptions) BareOptions else RubricOptions
            )
    }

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
    private def scoreAll(model: Decider, variant: Variant, cases: List[FrozenCase], threads: Int): List[Scored] =
    {
        val pool = Executors.newFixedThreadPool(math.max(1, threads))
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

    /**
     *  Derives the binary reference label for a case from its qwen verdict.
     *  Strict framing: true when fully correct. Lenient framing: true when wrong.
     *  @param v Variant; only meaningful for binary variants.
     *  @param qwenVerdict The qwen three-way verdict.
     *  @return `"true"` or `"false"` as the model would emit them.
     */
    private def qwenBinaryLabel(v: Variant, qwenVerdict: String): String = v match
    {
        case Variant.BinaryStrict  => if (qwenVerdict == "correct") "true" else "false"
        case Variant.BinaryLenient => if (qwenVerdict == "wrong") "true" else "false"
        case _                     => qwenVerdict
    }

    /**
     *  Computes aggregate metrics for one variant. Score variants report three-way
     *  agreement and per-class recall; binary variants report agreement against the
     *  derived binary label, recall of the flagged class (`targetRecall`) and false
     *  alarms on the other class.
     *  @param name Variant label.
     *  @param v Variant, to decide the metric shape.
     *  @param scored Scored cases.
     *  @return Metrics bundle.
     */
    private def metricsOf(name: String, v: Variant, scored: List[Scored]): VariantMetrics =
    {
        val binary = isBinary(v)
        val ref    = scored.map(s => s -> qwenBinaryLabel(v, s.qwen))
        val untrunc = ref.filterNot(_._1.truncated)
        val confusion = ref.groupBy((s, r) => (r, s.shadow)).view.mapValues(_.size).toMap
        def recall(verdict: String): (Int, Int) =
            (scored.count(s => s.qwen == verdict && s.shadow == verdict), scored.count(_.qwen == verdict))
        // target class: deficient answers under strict framing, wrong answers under lenient
        val target = if (v == Variant.BinaryLenient) "true" else "false"
        val targetRecall = (ref.count((s, r) => r == target && s.shadow == target), ref.count((_, r) => r == target))
        val falseAlarms  = (ref.count((s, r) => r != target && s.shadow == target), ref.count((_, r) => r != target))
        VariantMetrics(
            variant          = name,
            binary           = binary,
            agreement        = (ref.count((s, r) => r == s.shadow), scored.size),
            agreementUntrunc = (untrunc.count((s, r) => r == s.shadow), untrunc.size),
            partialRecall    = if (binary) (0, 0) else recall("partial"),
            leniency         = if (binary) 0 else scored.count(s => s.qwen == "partial" && s.shadow == "correct"),
            wrongRecall      = if (binary) (0, 0) else recall("wrong"),
            correctRecall    = if (binary) (0, 0) else recall("correct"),
            meanExpected     = if (binary) Map.empty else VerdictOrder.map { verdict =>
                val group = scored.filter(_.qwen == verdict)
                verdict -> (if (group.isEmpty) 0.0 else group.map(_.expectedLevel).sum / group.size)
            }.toMap,
            truncations      = scored.count(_.truncated),
            confusion        = confusion,
            targetRecall     = if (binary) targetRecall else (0, 0),
            falseAlarms      = if (binary) falseAlarms else (0, 0)
        )
    }

    /**
     *  Writes machine-readable per-variant results.
     *  @param path    Output path.
     *  @param metrics Per-variant metrics.
     */
    private def writeJson(path: Path, metrics: List[VariantMetrics]): Unit =
    {
        val json = ujson.Obj("variants" -> ujson.Arr(metrics.map { m =>
            ujson.Obj(
                "variant"            -> m.variant,
                "binary"             -> m.binary,
                "agreement"          -> ujson.Obj("hits" -> m.agreement._1, "total" -> m.agreement._2),
                "agreementUntruncated" -> ujson.Obj("hits" -> m.agreementUntrunc._1, "total" -> m.agreementUntrunc._2),
                "partialRecall"      -> ujson.Obj("hits" -> m.partialRecall._1, "total" -> m.partialRecall._2),
                "leniency"           -> m.leniency,
                "wrongRecall"        -> ujson.Obj("hits" -> m.wrongRecall._1, "total" -> m.wrongRecall._2),
                "correctRecall"      -> ujson.Obj("hits" -> m.correctRecall._1, "total" -> m.correctRecall._2),
                "meanExpectedLevel"  -> ujson.Obj.from(m.meanExpected.toList.map((k, v) => k -> ujson.Num(v))),
                "truncations"        -> m.truncations,
                "targetRecall"       -> ujson.Obj("hits" -> m.targetRecall._1, "total" -> m.targetRecall._2),
                "falseAlarms"        -> ujson.Obj("hits" -> m.falseAlarms._1, "total" -> m.falseAlarms._2),
                "confusion"          -> ujson.Obj.from(m.confusion.toList.map { case ((q, s), n) => s"$q->$s" -> ujson.Num(n) })
            )
        }: _*))
        Files.writeString(path, ujson.write(json, indent = 2), StandardCharsets.UTF_8)
    }

    /**
     *  Writes the human-readable variant report: score and binary tables, calibration
     *  sketch and per-variant confusion matrices.
     *  @param path      Output path.
     *  @param metrics   Per-variant metrics.
     *  @param config    Run configuration.
     *  @param caseCount Frozen sample size.
     */
    private def writeReport(path: Path, metrics: List[VariantMetrics], config: Config, caseCount: Int): Unit =
    {
        val sb = new StringBuilder
        sb.append("# Decision-judge rendering variants\n\n")
        sb.append(s"Model: `${config.model}` — frozen baseline sample, $caseCount cases. Same cases and same model in every variant; only the rendering changes.\n\n")
        sb.append("Methodology and the pre-registered decision rule: see the `DecisionJudgeVariants` Scaladoc.\n\n")
        val scoreVariants  = metrics.filterNot(_.binary)
        val binaryVariants = metrics.filter(_.binary)

        sb.append("## Three-way (score) variants\n\n")
        sb.append("| variant | agreement | agreement (untruncated) | **partial recall** | leniency (partial→correct) | wrong recall | truncated |\n")
        sb.append("|---|---|---|---|---|---|---|\n")
        for (m <- scoreVariants)
        {
            sb.append(f"| ${m.variant} | ${m.agreement._1}/${m.agreement._2} | ${m.agreementUntrunc._1}/${m.agreementUntrunc._2} | **${m.partialRecall._1}/${m.partialRecall._2}** | ${m.leniency} | ${m.wrongRecall._1}/${m.wrongRecall._2} | ${m.truncations} |\n")
        }
        sb.append("\n## Binary (noul) variants\n\n")
        sb.append("Strict: true = fully correct, false = partial or wrong. Lenient: true = fundamentally wrong, false = partial or correct.\n\n")
        sb.append("| variant | agreement | caught (deficient / wrong) | false alarms | truncated |\n|---|---|---|---|---|\n")
        for (m <- binaryVariants)
        {
            val label = if (m.variant == "binaryLenient") "wrong" else "deficient"
            sb.append(f"| ${m.variant} | ${m.agreement._1}/${m.agreement._2} | $label ${m.targetRecall._1}/${m.targetRecall._2} | ${m.falseAlarms._1}/${m.falseAlarms._2} | ${m.truncations} |\n")
        }
        sb.append("\n## Calibration sketch: mean expected level (0=wrong .. 2=correct) by qwen verdict\n\n")
        sb.append("| variant | wrong | partial | correct | monotone? |\n|---|---|---|---|---|\n")
        for (m <- scoreVariants)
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
            val labels = if (m.binary) Vector("true", "false") else VerdictOrder
            sb.append("| | " + labels.mkString(" | ") + " |\n|---|---|---|---|\n")
            for (qv <- labels)
            {
                val row = labels.map(sv => m.confusion.getOrElse((qv, sv), 0))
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
