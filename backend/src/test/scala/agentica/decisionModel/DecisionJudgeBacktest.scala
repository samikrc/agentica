package agentica.decisionModel

import agentica.platform.AppDirs
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId}
import java.util.concurrent.{Callable, Executors}
import scala.collection.immutable.ListMap
import scala.util.Using

/**
 *  Decision-model backtest: builds (or reuses) a frozen sample of real eval judgments,
 *  runs every configured rendering variant against it, and writes per-provider reports,
 *  machine-readable results and a manual-verification UI.
 *
 *  This tool merges what were previously two programs: sample building and baseline
 *  scoring (`DecisionJudgeBacktest`) and the rendering-variant matrix
 *  (`DecisionJudgeVariants`). The baseline variant is simply variant 1, so a separate
 *  scoring path no longer exists.
 *
 *  ## Configuration
 *
 *  Everything is driven by `decision-config.json` (see `DecisionConfig`): the provider
 *  list supplies the models/engines, `variants` optionally narrows the matrix, and the
 *  `sample` block controls sample building. The only CLI flag is `--dry-run`.
 *
 *  ## Phase A — sample building
 *
 *  Unless `sample.rebuild` is set and an existing sample is present, the sample is built
 *  from eval run artifacts: scan the state and logs trees, keep sweeps whose manifest
 *  `judgeModel` starts with the configured prefix, keep the last `sample.runs` runs,
 *  harvest judged answers, deduplicate identical (document, question, answer) triples,
 *  and sample `sample.target` cases with minority-verdict preference and round-robin
 *  question balance. The sample is written to the configured stable path and copied into
 *  each run directory for provenance.
 *
 *  ## Phase B — variants
 *
 *  Each non-skipped provider runs the selected variants over the sample (capped by the
 *  provider's `limit`). Score variants (`baseline`, `rubricInState`, `bareOptions`,
 *  `answerFirst`) report three-way agreement, per-class recall, leniency, calibration
 *  monotonicity and within-question concordance. Binary variants (`binaryStrict`,
 *  `binaryLenient`) report agreement against the derived binary label, target-class
 *  recall and false alarms.
 *
 *  ## Phase C — outputs
 *
 *  Under `AppDirs.dataDir/decision-judge/<run-ts>/`: `<label>-results.json` (aggregates
 *  plus per-case verdicts and probabilities), `<label>-report.md`, run-level `verify.html`
 *  (blind-first manual verification UI built from the baseline variant), `sample.json`
 *  and `config.json` snapshots.
 *
 *  ## Run
 *
 *  `--dry-run` builds the sample when it is missing (local-only work) and prints the
 *  rendered request payload for every provider/variant without sending anything.
 *
 *  From backend/:
 *  {{{
 *    mvn test-compile exec:exec -Dexec.classpathScope=test \
 *      -Dexec.args="-classpath %classpath agentica.decisionModel.DecisionJudgeBacktest [--dry-run]"
 *  }}}
 */
object DecisionJudgeBacktest
{

    /** Timestamped output root for judge-backtest runs. */
    private val OutputRoot: Path = AppDirs.dataDir.resolve("decision-judge")

    /** Verdict ordering: rubric level 0 first, matching [[DecisionKind.Score]] semantics. */
    private val VerdictOrder = Vector("wrong", "partial", "correct")

    /** Compact rendering of the judge's non-procedural rules, used by `rubricInState`. */
    private val RubricRules =
        "Evaluation rules: an answer missing an essential fact is partial. " +
        "An answer adding a substantive unsupported claim is partial, not correct. " +
        "A contradicted central conclusion is wrong. " +
        "Ignore harmless elaboration and accept equivalent wording."

    /** The typed question shown to the model for score variants. */
    private val DecisionQuestion =
        "Compare the candidate answer to the reference answer for the question. " +
        "Judge factual correctness and completeness by meaning, not exact wording. Which verdict applies?"

    /** Rubric-compressed verdict definitions used by every score variant except `bareOptions`. */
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

    /** All variants in report order. */
    private val AllVariants: List[Variant] = Variant.values.toList

    /** One located sweep artifact: a questions.json plus its judge provenance. */
    private case class Sweep(run: String, doc: String, provider: String, sessionType: String, questionsPath: Path, judgeModel: String)

    /** One unique (question, answer) pair harvested from the sweeps. */
    private case class Pair(
        doc:          String,
        question:     String,
        category:     String,
        reference:    String,
        answer:       String,
        qwenVerdict:  String,
        rationale:    String,
        provider:     String,
        run:          String,
        sessionType:  String,
        hash:         String
    )

    /** One scored case under one variant. */
    private case class Scored(
        id:            String,
        pair:          Pair,
        variant:       Variant,
        shadow:        String,
        expectedLevel: Double,
        truncated:     Boolean,
        latencyMs:     Long,
        probabilities: ListMap[String, Double]
    )

    /** Aggregate metrics for one variant. */
    private case class VariantMetrics(
        variant:          String,
        binary:           Boolean,
        agreement:        (Int, Int),
        agreementUntrunc: (Int, Int),
        partialRecall:    (Int, Int),
        leniency:         Int,
        wrongRecall:      (Int, Int),
        correctRecall:    (Int, Int),
        meanExpected:     Map[String, Double],
        truncations:      Int,
        confusion:        Map[(String, String), Int],
        targetRecall:     (Int, Int),
        falseAlarms:      (Int, Int),
        concordant:       Int,
        discordant:       Int,
        tied:             Int,
        latencyP50:       Long,
        latencyP95:       Long
    )

    /** Per-provider outcome bundle. */
    private case class ProviderRun(
        provider: DecisionProvider,
        variants: List[Variant],
        metrics:  List[VariantMetrics],
        scored:   Map[Variant, List[Scored]]
    )

    /**
     *  Runs the backtest: load config, build or reuse the sample, score providers and write outputs.
     *  @param args Only `--dry-run` is accepted.
     */
    def main(args: Array[String]): Unit =
    {
        val dryRun = args.toList match
        {
            case Nil              => false
            case "--dry-run" :: Nil => true
            case other            => throw new IllegalArgumentException(s"unknown arguments: $other (only --dry-run is supported)")
        }

        val config  = DecisionConfig.load()
        val variants = resolveVariants(config)
        val sample  = prepareSample(config.sample)
        println(s"sample: ${sample._1.size} cases (${if (sample._2) "rebuilt" else "reused"}); conflicts: ${sample._3}")
        println(s"variants: ${variants.map(variantName).mkString(", ")}")

        if (dryRun)
        {
            printDryRun(config, variants, sample._1)
            return
        }

        val runDir = OutputRoot.resolve(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(Instant.now().atZone(ZoneId.systemDefault())))
        Files.createDirectories(runDir)
        writeSample(runDir.resolve("sample.json"), sample._1)
        writeConfigSnapshot(runDir.resolve("config.json"))

        val runs = scala.collection.mutable.ArrayBuffer[ProviderRun]()
        for (provider <- config.providers if !provider.skip)
        {
            println(s"--- provider ${provider.label} (${provider.engine}) ---")
            val cases = provider.limit.map(sample._1.take).getOrElse(sample._1)
            val run   = scoreProvider(provider, variants, cases)
            runs += run
            writeResults(runDir.resolve(s"${provider.label}-results.json"), run)
            writeReport(runDir.resolve(s"${provider.label}-report.md"), run, cases.size, sample._3)
            println(s"  outputs written for ${provider.label}")
        }
        writeVerifyHtml(runDir.resolve("verify.html"), runs.toList)
        println(s"run directory: $runDir")
    }

    /**
     *  Resolves the configured variant subset, validating names.
     *  @param config Loaded configuration.
     *  @return Variants to run in report order.
     *  @throws IllegalArgumentException on an unknown variant name.
     */
    private def resolveVariants(config: DecisionConfig): List[Variant] =
    {
        config.variants match
        {
            case None => AllVariants
            case Some(names) =>
                val selected = names.map { n =>
                    AllVariants.find(v => variantName(v) == n)
                        .getOrElse(throw new IllegalArgumentException(s"unknown variant '$n'; known: ${AllVariants.map(variantName).mkString(", ")}"))
                }
                AllVariants.filter(selected.contains)
        }
    }

    /**
     *  Builds the sample when required, otherwise loads the existing one.
     *  @param sampleConfig Sample settings from the configuration.
     *  @return Tuple of (pairs, rebuilt flag, conflicting re-judgments).
     */
    private def prepareSample(sampleConfig: DecisionSampleConfig): (List[Pair], Boolean, Int) =
    {
        val path = sampleConfig.path.getOrElse(OutputRoot.resolve("sample.json"))
        if (sampleConfig.rebuild || !Files.exists(path))
        {
            val (pairs, conflicts) = buildSample(sampleConfig)
            Files.createDirectories(path.getParent)
            writeSample(path, pairs)
            (pairs, true, conflicts)
        }
        else
        {
            (loadSample(path), false, 0)
        }
    }

    /**
     *  Builds the frozen sample from eval run artifacts: scan, filter by judge prefix,
     *  harvest, deduplicate and sample.
     *  @param sampleConfig Sample settings.
     *  @return Unique pairs plus the count of conflicting duplicate verdicts dropped.
     */
    private def buildSample(sampleConfig: DecisionSampleConfig): (List[Pair], Int) =
    {
        val sweeps = scanSweeps()
        val kept   = sweeps.filter(_.judgeModel.startsWith(sampleConfig.judgeModelPrefix))
        val runs   = kept.map(_.run).distinct.sorted
        val window = runs.takeRight(sampleConfig.runs).toSet
        val selected = kept.filter(s => window(s.run))
        println(s"scanned ${sweeps.size} sweep artifacts; ${kept.size} match prefix '${sampleConfig.judgeModelPrefix}' across ${runs.size} runs; keeping ${window.size} runs (${selected.size} sweeps)")
        val (pairs, conflicts) = harvest(selected)
        (sampleCases(pairs, sampleConfig.target), conflicts)
    }

    /**
     *  Scans both artifact trees for sweep questions files and joins judge provenance
     *  from state-tree manifests.
     *  @return All located sweeps, deduplicated on (run, document, provider, sessionType).
     */
    private def scanSweeps(): List[Sweep] =
    {
        val stateRoot = AppDirs.evalsDir
        val logsRoot  = AppDirs.logsDir

        def judgeOf(run: String, doc: String, provider: String): String =
        {
            val inState = stateRoot.resolve(run).resolve(doc).resolve(provider).resolve("manifest.json")
            val inLogs  = logsRoot.resolve(run).resolve(doc).resolve(provider).resolve("manifest.json")
            val path    = if (Files.exists(inState)) inState else inLogs
            try ujson.read(Files.readString(path))("judgeModel").str
            catch case _: Exception => ""
        }

        def scanTree(root: Path): List[(String, String, String, String, Path)] =
        {
            if (!Files.isDirectory(root)) return Nil
            val buf = scala.collection.mutable.ArrayBuffer[(String, String, String, String, Path)]()
            for (run <- sortedChildren(root) if !run.startsWith("."))
            {
                for (doc <- sortedChildren(root.resolve(run)) if doc != "smoke"; provider <- sortedChildren(root.resolve(run).resolve(doc)); sessionType <- sortedChildren(root.resolve(run).resolve(doc).resolve(provider)))
                {
                    val qf = root.resolve(run).resolve(doc).resolve(provider).resolve(sessionType).resolve("questions.json")
                    if (Files.exists(qf)) buf += ((run, doc, provider, sessionType, qf))
                }
            }
            buf.toList
        }

        val merged = scala.collection.mutable.LinkedHashMap[(String, String, String, String), Sweep]()
        for ((run, doc, provider, sessionType, qf) <- scanTree(stateRoot) ++ scanTree(logsRoot))
        {
            merged.getOrElseUpdate((run, doc, provider, sessionType), Sweep(run, doc, provider, sessionType, qf, judgeOf(run, doc, provider)))
        }
        merged.values.toList
    }

    /**
     *  Lists child directory names of a directory, sorted; empty when missing.
     *  @param dir Directory to list.
     *  @return Sorted child directory names.
     */
    private def sortedChildren(dir: Path): List[String] =
    {
        if (!Files.isDirectory(dir)) return Nil
        val stream = Files.list(dir)
        try stream.filter(Files.isDirectory(_)).map(_.getFileName.toString).sorted().toArray.map(_.toString).toList
        finally stream.close()
    }

    /**
     *  Harvests judged records from sweeps into unique (question, answer) pairs, counting
     *  conflicting duplicate verdicts instead of silently keeping one.
     *  @param sweeps Selected sweeps within the run window.
     *  @return Unique pairs plus the number of conflicting duplicate verdicts dropped.
     */
    private def harvest(sweeps: List[Sweep]): (List[Pair], Int) =
    {
        def strOr(record: ujson.Value, key: String): String =
            record.obj.get(key).filter(_ != ujson.Null).map(_.str).getOrElse("")
        val seen      = scala.collection.mutable.LinkedHashMap[(String, String, String), Pair]()
        var conflicts = 0
        for (sweep <- sweeps)
        {
            val records = ujson.read(Files.readString(sweep.questionsPath)).arr
            for (rec <- records)
            {
                val verdict = strOr(rec, "verdict")
                val judged  = strOr(rec, "judgeStatus") == "judged"
                val answer  = strOr(rec, "actualAnswer").trim
                if (judged && VerdictOrder.contains(verdict) && answer.nonEmpty)
                {
                    val question = rec.obj("question").str
                    val key      = (sweep.doc, question, answer)
                    seen.get(key) match
                    {
                        case Some(existing) => if (existing.qwenVerdict != verdict) conflicts += 1
                        case None =>
                            seen(key) = Pair(
                                doc         = sweep.doc,
                                question    = question,
                                category    = strOr(rec, "category"),
                                reference   = strOr(rec, "referenceAnswer"),
                                answer      = answer,
                                qwenVerdict = verdict,
                                rationale   = strOr(rec, "judgeRationale"),
                                provider    = sweep.provider,
                                run         = sweep.run,
                                sessionType = sweep.sessionType,
                                hash        = sha256(answer).take(12)
                            )
                    }
                }
            }
        }
        (seen.values.toList, conflicts)
    }

    /**
     *  Round-robin minority-preferred sampling: within each question, pairs are ordered
     *  wrong-first then partial then correct; selection cycles over questions so every
     *  question contributes equally and scarce minority verdicts surface first.
     *  @param pairs  Unique harvested pairs.
     *  @param target Maximum number of cases.
     *  @return The sample in selection order.
     */
    private def sampleCases(pairs: List[Pair], target: Int): List[Pair] =
    {
        def priority(verdict: String): Int = VerdictOrder.indexOf(verdict)
        val groups = pairs.groupBy(p => (p.doc, p.question)).toList
            .sortBy(_._1)
            .map { case (_, ps) => ps.sortBy(p => (priority(p.qwenVerdict), p.hash)).toVector }
        val out = scala.collection.mutable.ArrayBuffer[Pair]()
        var round = 0
        var added = true
        while (out.size < target && added)
        {
            added = false
            for (group <- groups if out.size < target)
            {
                if (round < group.size)
                {
                    out += group(round)
                    added = true
                }
            }
            round += 1
        }
        out.toList
    }

    /**
     *  Reads a frozen sample written by this tool.
     *  @param path Sample JSON path.
     *  @return Frozen pairs in file order.
     */
    private def loadSample(path: Path): List[Pair] =
    {
        def strOr(rec: ujson.Value, key: String): String =
            rec.obj.get(key).filter(_ != ujson.Null).map(_.str).getOrElse("")
        ujson.read(Files.readString(path))("cases").arr.map { rec =>
            Pair(
                doc         = strOr(rec, "document"),
                question    = strOr(rec, "question"),
                category    = strOr(rec, "category"),
                reference   = strOr(rec, "referenceAnswer"),
                answer      = strOr(rec, "actualAnswer"),
                qwenVerdict = strOr(rec, "qwenVerdict"),
                rationale   = strOr(rec, "qwenRationale"),
                provider    = strOr(rec, "provider"),
                run         = strOr(rec, "run"),
                sessionType = strOr(rec, "sessionType"),
                hash        = sha256(strOr(rec, "actualAnswer")).take(12)
            )
        }.toList
    }

    /**
     *  Prints the request payload for every provider and variant on the first sample case,
     *  without sending anything. Used to verify rendering and hosted payload shapes.
     *  @param config   Loaded configuration.
     *  @param variants Variants to print.
     *  @param cases    Frozen sample.
     */
    private def printDryRun(config: DecisionConfig, variants: List[Variant], cases: List[Pair]): Unit =
    {
        require(cases.nonEmpty, "sample is empty — cannot render dry-run payloads")
        val first = cases.head
        for (provider <- config.providers if !provider.skip)
        {
            println(s"=== provider ${provider.label} (${provider.engine}) ===")
            Using.resource(provider.open()) { decider =>
                for (variant <- variants)
                {
                    val request = requestOf(variant, first)
                    val body = decider match
                    {
                        case h: HostedDecisionModel => h.payloadFor(request)
                        case _ => ujson.write(ujson.Obj(
                            "kind"     -> variantName(variant),
                            "state"    -> request.state,
                            "question" -> request.question,
                            "options"  -> ujson.Arr(request.options.map(o => ujson.Obj("id" -> o.id, "description" -> o.description))*)
                        ), indent = 2)
                    }
                    println(s"--- ${variantName(variant)} (case ${first.hash}) ---")
                    println(body)
                }
            }
        }
        println("dry run: no decisions executed")
    }

    /**
     *  Scores one provider across the selected variants.
     *  @param provider Provider configuration.
     *  @param variants Variants to run.
     *  @param cases    Frozen cases (already capped by the provider limit).
     *  @return Per-provider outcome bundle.
     */
    private def scoreProvider(provider: DecisionProvider, variants: List[Variant], cases: List[Pair]): ProviderRun =
    {
        Using.resource(provider.open()) { decider =>
            // local inference is CPU-bound and thread-safe; hosted calls are kept to two
            // workers to avoid rate-limit bursts and surprise spend
            val threads = if (provider.engine == "local") 4 else 2
            val scored  = variants.map { variant =>
                val start = System.nanoTime()
                val results = scoreVariant(decider, variant, cases, threads)
                val elapsed = (System.nanoTime() - start) / 1000000000
                val m = metricsOf(variantName(variant), variant, results)
                println(f"  ${variantName(variant)}%-13s agreement ${m.agreement._1}/${m.agreement._2}  partial-recall ${m.partialRecall._1}/${m.partialRecall._2}  leniency ${m.leniency}  truncated ${m.truncations}  (${elapsed}s)")
                (variant, results, m)
            }
            ProviderRun(provider, variants, scored.map(_._3), scored.map(s => s._1 -> s._2).toMap)
        }
    }

    /**
     *  Scores every case under one variant, preserving order and capping workers.
     *  @param decider Decider to use.
     *  @param variant Variant to run.
     *  @param cases   Frozen cases.
     *  @param threads Worker count.
     *  @return Scored cases in input order.
     */
    private def scoreVariant(decider: Decider, variant: Variant, cases: List[Pair], threads: Int): List[Scored] =
    {
        val pool = Executors.newFixedThreadPool(math.max(1, threads))
        try
        {
            val futures = cases.zipWithIndex.map { case (p, idx) =>
                pool.submit(new Callable[Scored] {
                    def call(): Scored =
                    {
                        val result = decider.decide(requestOf(variant, p))
                        Scored(f"c${idx + 1}%03d", p, variant, result.winner, result.expectedLevel.getOrElse(0.0),
                               result.truncated, result.latencyMs, result.probabilities)
                    }
                })
            }
            futures.map(_.get())
        }
        finally pool.shutdown()
    }

    /**
     *  Renders the eval judgment triple as decision state, in the judge's own ordering.
     *  @param p The case pair.
     *  @return The decision state text.
     */
    private def renderState(p: Pair): String =
        s"Question: ${p.question}\nReference answer: ${p.reference}\nCandidate answer: ${p.answer}"

    /**
     *  Builds the decision request for a case under a variant.
     *  @param variant Variant.
     *  @param p       Case pair.
     *  @return The decision request.
     */
    private def requestOf(variant: Variant, p: Pair): DecisionRequest = variant match
    {
        case Variant.Baseline | Variant.BareOptions | Variant.BinaryStrict | Variant.BinaryLenient =>
            val kind = if (isBinary(variant)) DecisionKind.NoUl else DecisionKind.Score
            val question = variant match
            {
                case Variant.BinaryStrict  => "Is the candidate answer fully correct for the question — every essential fact satisfied, with no substantive unsupported or contradictory claims?"
                case Variant.BinaryLenient => "Is the candidate answer fundamentally wrong for the question — the central conclusion incorrect or contradicted, or the question not answered?"
                case _                     => DecisionQuestion
            }
            val options = variant match
            {
                case Variant.BareOptions    => BareOptions
                case Variant.BinaryStrict   => BinaryStrictOptions
                case Variant.BinaryLenient  => BinaryLenientOptions
                case _                      => RubricOptions
            }
            DecisionRequest(kind, renderState(p), question, options)
        case Variant.RubricInState =>
            DecisionRequest(DecisionKind.Score, s"$RubricRules\n${renderState(p)}", DecisionQuestion, RubricOptions)
        case Variant.AnswerFirst =>
            DecisionRequest(DecisionKind.Score,
                s"Question: ${p.question}\nCandidate answer: ${p.answer}\nReference answer: ${p.reference}",
                DecisionQuestion, RubricOptions)
    }

    /**
     *  Whether a variant uses the two-way noul framing.
     *  @param v Variant.
     *  @return True for the binary variants.
     */
    private def isBinary(v: Variant): Boolean = v match
    {
        case Variant.BinaryStrict | Variant.BinaryLenient => true
        case _                                            => false
    }

    /**
     *  Human-readable variant name used in reports and configuration.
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
     *  Derives the binary reference label for a case from its qwen verdict.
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
     *  Computes aggregate metrics for one variant.
     *  @param name   Variant label.
     *  @param variant Variant, to decide the metric shape.
     *  @param scored Scored cases.
     *  @return Metrics bundle.
     */
    private def metricsOf(name: String, variant: Variant, scored: List[Scored]): VariantMetrics =
    {
        val binary  = isBinary(variant)
        val ref     = scored.map(s => s -> qwenBinaryLabel(variant, s.pair.qwenVerdict))
        val untrunc = ref.filterNot(_._1.truncated)
        val confusion = ref.groupBy((s, r) => (r, s.shadow)).view.mapValues(_.size).toMap
        def recall(verdict: String): (Int, Int) =
            (scored.count(s => s.pair.qwenVerdict == verdict && s.shadow == verdict), scored.count(_.pair.qwenVerdict == verdict))
        val target = if (variant == Variant.BinaryLenient) "true" else "false"
        val targetRecall = (ref.count((s, r) => r == target && s.shadow == target), ref.count((_, r) => r == target))
        val falseAlarms  = (ref.count((s, r) => r != target && s.shadow == target), ref.count((_, r) => r != target))

        var concordant = 0; var discordant = 0; var tied = 0
        val byQuestion = scored.groupBy(s => (s.pair.doc, s.pair.question))
        for ((_, group) <- byQuestion; a <- group; b <- group if a.id < b.id)
        {
            val qa = VerdictOrder.indexOf(a.pair.qwenVerdict)
            val qb = VerdictOrder.indexOf(b.pair.qwenVerdict)
            if (qa != qb)
            {
                val qwenOrder  = qa.compare(qb)
                val shadowDiff = a.expectedLevel - b.expectedLevel
                if (math.abs(shadowDiff) < 0.02) tied += 1
                else if ((qwenOrder < 0 && a.expectedLevel < b.expectedLevel) || (qwenOrder > 0 && a.expectedLevel > b.expectedLevel)) concordant += 1
                else discordant += 1
            }
        }

        val latencies = scored.map(_.latencyMs).toVector
        VariantMetrics(
            variant          = name,
            binary           = binary,
            agreement        = (ref.count((s, r) => r == s.shadow), scored.size),
            agreementUntrunc = (untrunc.count((s, r) => r == s.shadow), untrunc.size),
            partialRecall    = if (binary) (0, 0) else recall("partial"),
            leniency         = if (binary) 0 else scored.count(s => s.pair.qwenVerdict == "partial" && s.shadow == "correct"),
            wrongRecall      = if (binary) (0, 0) else recall("wrong"),
            correctRecall    = if (binary) (0, 0) else recall("correct"),
            meanExpected     = if (binary) Map.empty else VerdictOrder.map { v =>
                val group = scored.filter(_.pair.qwenVerdict == v)
                v -> (if (group.isEmpty) 0.0 else group.map(_.expectedLevel).sum / group.size)
            }.toMap,
            truncations      = scored.count(_.truncated),
            confusion        = confusion,
            targetRecall     = if (binary) targetRecall else (0, 0),
            falseAlarms      = if (binary) falseAlarms else (0, 0),
            concordant       = concordant,
            discordant       = discordant,
            tied             = tied,
            latencyP50       = percentile(latencies, 0.5),
            latencyP95       = percentile(latencies, 0.95)
        )
    }

    /**
     *  Short content hash for deterministic tie-breaking in sampling.
     *  @param text Input text.
     *  @return Hex-encoded SHA-256 digest.
     */
    private def sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)).map("%02x".format(_)).mkString

    /**
     *  Nearest-rank percentile of latency samples.
     *  @param samples Latency samples in any order.
     *  @param p       Percentile fraction in `[0, 1]`.
     *  @return The percentile value in milliseconds.
     */
    private def percentile(samples: Vector[Long], p: Double): Long =
        if (samples.isEmpty) 0L else samples.sorted.apply(math.min(samples.size - 1, (p * samples.size).toInt))

    /**
     *  Writes the frozen input sample — the immutable basis for reuse and verification.
     *  @param path   Output path.
     *  @param sample Sampled pairs in selection order.
     */
    private def writeSample(path: Path, sample: List[Pair]): Unit =
    {
        val json = ujson.Obj(
            "frozen"    -> Instant.now().toString,
            "caseCount" -> sample.size,
            "cases"     -> ujson.Arr(sample.zipWithIndex.map { case (p, idx) =>
                ujson.Obj(
                    "id"              -> f"c${idx + 1}%03d",
                    "document"        -> p.doc,
                    "question"        -> p.question,
                    "category"        -> p.category,
                    "referenceAnswer" -> p.reference,
                    "actualAnswer"    -> p.answer,
                    "qwenVerdict"     -> p.qwenVerdict,
                    "qwenRationale"   -> p.rationale,
                    "provider"        -> p.provider,
                    "run"             -> p.run,
                    "sessionType"     -> p.sessionType
                )
            }*)
        )
        Files.writeString(path, ujson.write(json, indent = 2), StandardCharsets.UTF_8)
    }

    /** Writes the configuration snapshot used for the run. @param path Output path. */
    private def writeConfigSnapshot(path: Path): Unit =
        Files.writeString(path, Files.readString(DecisionConfig.ConfigFile), StandardCharsets.UTF_8)

    /**
     *  Writes machine-readable per-provider results with per-case verdicts and probabilities.
     *  @param path Output path.
     *  @param run  Provider outcome bundle.
     */
    private def writeResults(path: Path, run: ProviderRun): Unit =
    {
        val json = ujson.Obj(
            "provider" -> ujson.Obj(
                "label"  -> run.provider.label,
                "engine" -> run.provider.engine,
                "model"  -> run.provider.model
            ),
            "variants" -> ujson.Arr(run.metrics.map { m =>
                ujson.Obj(
                    "variant"              -> m.variant,
                    "binary"               -> m.binary,
                    "agreement"            -> ujson.Obj("hits" -> m.agreement._1, "total" -> m.agreement._2),
                    "agreementUntruncated" -> ujson.Obj("hits" -> m.agreementUntrunc._1, "total" -> m.agreementUntrunc._2),
                    "partialRecall"        -> ujson.Obj("hits" -> m.partialRecall._1, "total" -> m.partialRecall._2),
                    "leniency"             -> m.leniency,
                    "wrongRecall"          -> ujson.Obj("hits" -> m.wrongRecall._1, "total" -> m.wrongRecall._2),
                    "correctRecall"        -> ujson.Obj("hits" -> m.correctRecall._1, "total" -> m.correctRecall._2),
                    "meanExpectedLevel"    -> ujson.Obj.from(m.meanExpected.toList.map((k, v) => k -> ujson.Num(v))),
                    "truncations"          -> m.truncations,
                    "targetRecall"         -> ujson.Obj("hits" -> m.targetRecall._1, "total" -> m.targetRecall._2),
                    "falseAlarms"          -> ujson.Obj("hits" -> m.falseAlarms._1, "total" -> m.falseAlarms._2),
                    "concordance"          -> ujson.Obj("concordant" -> m.concordant, "discordant" -> m.discordant, "tied" -> m.tied),
                    "latencyP50"           -> ujson.Num(m.latencyP50.toDouble),
                    "latencyP95"           -> ujson.Num(m.latencyP95.toDouble),
                    "confusion"            -> ujson.Obj.from(m.confusion.toList.map { case ((q, s), n) => s"$q->$s" -> ujson.Num(n) }),
                    "cases"                -> ujson.Arr(run.scored.getOrElse(variantOf(m.variant), Nil).map { c =>
                        ujson.Obj(
                            "id"            -> c.id,
                            "qwenVerdict"   -> c.pair.qwenVerdict,
                            "shadowVerdict" -> c.shadow,
                            "expectedLevel" -> c.expectedLevel,
                            "truncated"     -> c.truncated,
                            "latencyMs"     -> ujson.Num(c.latencyMs.toDouble),
                            "probabilities" -> ujson.Obj.from(c.probabilities.toList.map((k, v) => k -> ujson.Num(v)))
                        )
                    }*)
                )
            }*)
        )
        Files.writeString(path, ujson.write(json, indent = 2), StandardCharsets.UTF_8)
    }

    /**
     *  Looks up a variant by its report name.
     *  @param name Variant label.
     *  @return The matching variant.
     */
    private def variantOf(name: String): Variant =
        AllVariants.find(v => variantName(v) == name).getOrElse(throw new IllegalArgumentException(s"unknown variant '$name'"))

    /**
     *  Writes the human-readable per-provider report, including the per-case section used
     *  for manual verification.
     *  @param path      Output path.
     *  @param run       Provider outcome bundle.
     *  @param caseCount Cases scored.
     *  @param conflicts Conflicting duplicate verdicts dropped during harvest.
     */
    private def writeReport(path: Path, run: ProviderRun, caseCount: Int, conflicts: Int): Unit =
    {
        val scoreMetrics  = run.metrics.filterNot(_.binary)
        val binaryMetrics = run.metrics.filter(_.binary)
        val sb = new StringBuilder
        sb.append(s"# Decision-judge backtest — ${run.provider.label}\n\n")
        sb.append(s"Engine: `${run.provider.engine}`, model: `${run.provider.model}` — $caseCount cases.\n\n")
        sb.append("Methodology and caveats: see the `DecisionJudgeBacktest` Scaladoc. ")
        sb.append("Clustered samples (repeated questions) are not independent; agreement is measured against the qwen judge, ")
        sb.append(s"which is itself noisy ($conflicts conflicting re-judgments of identical answers in the source data).\n\n")

        sb.append("## Three-way (score) variants\n\n")
        sb.append("| variant | agreement | agreement (untruncated) | **partial recall** | leniency (partial→correct) | wrong recall | truncated | p50 | p95 |\n")
        sb.append("|---|---|---|---|---|---|---|---|---|\n")
        for (m <- scoreMetrics)
        {
            sb.append(f"| ${m.variant} | ${m.agreement._1}/${m.agreement._2} | ${m.agreementUntrunc._1}/${m.agreementUntrunc._2} | **${m.partialRecall._1}/${m.partialRecall._2}** | ${m.leniency} | ${m.wrongRecall._1}/${m.wrongRecall._2} | ${m.truncations} | ${m.latencyP50}ms | ${m.latencyP95}ms |\n")
        }
        if (binaryMetrics.nonEmpty)
        {
            sb.append("\n## Binary (noul) variants\n\n")
            sb.append("Strict: true = fully correct, false = partial or wrong. Lenient: true = fundamentally wrong, false = partial or correct.\n\n")
            sb.append("| variant | agreement | caught (deficient / wrong) | false alarms | truncated |\n|---|---|---|---|---|\n")
            for (m <- binaryMetrics)
            {
                val label = if (m.variant == "binaryLenient") "wrong" else "deficient"
                sb.append(f"| ${m.variant} | ${m.agreement._1}/${m.agreement._2} | $label ${m.targetRecall._1}/${m.targetRecall._2} | ${m.falseAlarms._1}/${m.falseAlarms._2} | ${m.truncations} |\n")
            }
        }
        if (scoreMetrics.nonEmpty)
        {
            sb.append("\n## Calibration sketch: mean expected level (0=wrong .. 2=correct) by qwen verdict\n\n")
            sb.append("| variant | wrong | partial | correct | monotone? |\n|---|---|---|---|---|\n")
            for (m <- scoreMetrics)
            {
                val w = m.meanExpected.getOrElse("wrong", 0.0)
                val p = m.meanExpected.getOrElse("partial", 0.0)
                val c = m.meanExpected.getOrElse("correct", 0.0)
                sb.append(f"| ${m.variant} | $w%.3f | $p%.3f | $c%.3f | ${if (w < p && p < c) "yes" else "NO"} |\n")
            }
            sb.append("\n## Within-question concordance\n\n")
            sb.append("| variant | concordant | discordant | tied |\n|---|---|---|---|\n")
            for (m <- scoreMetrics) sb.append(s"| ${m.variant} | ${m.concordant} | ${m.discordant} | ${m.tied} |\n")
        }
        sb.append("\n## Confusion matrices (rows: qwen, columns: model)\n\n")
        for (m <- run.metrics)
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

        val baseline = run.scored.get(Variant.Baseline).orElse(run.scored.values.headOption).getOrElse(Nil)
        if (baseline.nonEmpty)
        {
            sb.append("## Per-case results (baseline variant)\n\n")
            sb.append("| id | document | category | qwen | model | p(wrong) | p(partial) | p(correct) | trunc | ms |\n")
            sb.append("|---|---|---|---|---|---|---|---|---|---|\n")
            for (c <- baseline)
            {
                val pw = c.probabilities.getOrElse("wrong", 0.0)
                val pp = c.probabilities.getOrElse("partial", 0.0)
                val pc = c.probabilities.getOrElse("correct", 0.0)
                val marker = if (c.shadow == c.pair.qwenVerdict) "" else " **✗**"
                sb.append(f"| ${c.id} | ${c.pair.doc.take(20)} | ${c.pair.category} | ${c.pair.qwenVerdict} | ${c.shadow}$marker | $pw%.2f | $pp%.2f | $pc%.2f | ${if (c.truncated) "yes" else ""} | ${c.latencyMs} |\n")
            }
            sb.append("\n## Case details for manual verification (baseline variant)\n\n")
            for (c <- baseline)
            {
                sb.append(s"### ${c.id} — qwen: ${c.pair.qwenVerdict}, model: ${c.shadow}\n\n")
                sb.append(s"**Question** (${c.pair.doc}, ${c.pair.category}, provider ${c.pair.provider}): ${c.pair.question}\n\n")
                sb.append(s"**Reference answer**: ${c.pair.reference}\n\n")
                sb.append(s"**Candidate answer**: ${c.pair.answer}\n\n")
                sb.append(s"**Qwen rationale**: ${c.pair.rationale}\n\n")
                sb.append(f"**Probabilities**: wrong=${c.probabilities.getOrElse("wrong", 0.0)}%.3f partial=${c.probabilities.getOrElse("partial", 0.0)}%.3f correct=${c.probabilities.getOrElse("correct", 0.0)}%.3f; expected level ${c.expectedLevel}%.3f; truncated=${c.truncated}\n\n")
            }
        }
        Files.writeString(path, sb.toString, StandardCharsets.UTF_8)
    }

    /**
     *  Writes the single blind-first manual-verification UI for the run, using the
     *  committed `verify-template.html.tmpl` resource. One label per case: the human
     *  verdict is a property of the case, not of any model, so every model's baseline
     *  verdict is shown together after the reviewer commits their own verdict. Cases are
     *  shuffled with a fixed seed so position carries no signal, and bucket labels stay
     *  hidden until a verdict is picked by the template's own logic.
     *  @param path Output path.
     *  @param runs Provider outcome bundles for the run.
     */
    private def writeVerifyHtml(path: Path, runs: List[ProviderRun]): Unit =
    {
        val baselines = runs.flatMap(r => r.scored.get(Variant.Baseline).getOrElse(Nil).map(c => r.provider.label -> c))
        if (baselines.isEmpty) return
        val byId = baselines.groupBy(_._2.id).toList.sortBy(_._1)
        def bucketOf(qwen: String, verdicts: List[String]): (Int, String) =
        {
            if (verdicts.forall(_ == qwen)) (4, "agreement (spot-check)")
            else if (qwen == "partial" && verdicts.contains("correct")) (0, "qwen partial / model(s) correct")
            else if (qwen == "correct" && verdicts.contains("wrong")) (1, "qwen correct / model(s) wrong")
            else if (qwen == "wrong" && verdicts.exists(_ != "wrong")) (2, "qwen wrong / model(s) not-wrong")
            else if (qwen == "partial" && verdicts.contains("wrong")) (3, "qwen partial / model(s) wrong")
            else (5, "other disagreement")
        }
        val shuffled = scala.util.Random(42).shuffle(byId)
        val blob = ujson.write(ujson.Arr(shuffled.map { case (_, entries) =>
            val first    = entries.head._2
            val qwen     = first.pair.qwenVerdict
            val verdicts = entries.map(_._2.shadow)
            val (rank, label) = bucketOf(qwen, verdicts)
            ujson.Obj(
                "id"            -> first.id,
                "document"      -> first.pair.doc,
                "category"      -> first.pair.category,
                "provider"      -> first.pair.provider,
                "question"      -> first.pair.question,
                "reference"     -> first.pair.reference,
                "answer"        -> first.pair.answer,
                "qwenVerdict"   -> qwen,
                "qwenRationale" -> first.pair.rationale,
                "models"        -> ujson.Arr(entries.map { case (label, c) =>
                    ujson.Obj(
                        "label"         -> label,
                        "verdict"       -> c.shadow,
                        "probs"         -> ujson.Obj.from(c.probabilities.toList.map((k, v) => k -> ujson.Num(v))),
                        "expectedLevel" -> c.expectedLevel,
                        "truncated"     -> c.truncated
                    )
                }*),
                "bucket" -> label,
                "rank"   -> rank,
                "agree"  -> verdicts.forall(_ == qwen)
            )
        }*)).replace("</", "<\\/")
        val template = scala.io.Source.fromResource("decisionModel/verify-template.html.tmpl").mkString
        Files.writeString(path, template.replace("__CASES_BLOB__", blob), StandardCharsets.UTF_8)
    }
}
