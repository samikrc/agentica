package agentica.decisionModel

import agentica.platform.AppDirs
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import scala.collection.immutable.ListMap
import scala.util.Using

/**
 *  Offline backtest of the decision model as an eval-judge replacement (AG-64).
 *
 *  ## What this is
 *
 *  The eval harness judges each answer with a large LLM (historically GPT-OSS, later
 *  Qwen) using the triple (question, reference answer, candidate answer). This script
 *  replays that judgment offline with the embedded decision model over answers that
 *  already exist in eval run artifacts — no agent runs, no LLM server needed. We call
 *  it a *backtest* rather than a shadow because nothing runs alongside a live judge:
 *  historical judgments are replayed against a frozen sample.
 *
 *  ## Dataset selection
 *
 *  Artifacts are scattered across two parallel trees because the harness moved its
 *  artifact root mid-November:
 *    - state tree `~/.local/state/Agentica/evals/doc-eval-<ts>/<doc>/<provider>/` —
 *      always holds `manifest.json` (judge provenance); older runs also hold
 *      `<sessionType>/questions.json` here
 *    - logs tree `~/.local/share/Agentica/logs/doc-eval-<ts>/...` — newer runs hold
 *      `questions.json` here instead
 *  Both trees are scanned and merged on (run, document, provider, sessionType).
 *
 *  Filtering and sampling, in order:
 *    1. keep only sweeps whose manifest `judgeModel` starts with `qwen` — earlier
 *       GPT-OSS-judged runs are excluded because verdicts are not comparable
 *    2. keep the last `--runs` distinct runs (default 25) chronologically
 *    3. harvest judged records (`judgeStatus=judged`, verdict in correct/partial/wrong)
 *       and deduplicate identical (document, question, answer) triples — the same
 *       answer re-judged in several runs counts once (first-seen verdict wins; the
 *       number of conflicting re-judgments is reported as a data-quality note)
 *    4. group surviving pairs by (document, question); within a group order by
 *       verdict minority first (wrong < partial < correct), ties by content hash —
 *       deterministic, provider-agnostic
 *    5. round-robin across questions taking one pair per question per round until
 *       `--target` cases (default 100) or exhaustion; this balances questions and
 *       surfaces minority verdicts first, so wrong answers are all but guaranteed
 *       inclusion despite being scarce (~3% of unique pairs)
 *
 *  Repetition of a question with different answers is deliberate: cases sharing a
 *  question but differing in verdict form within-question controls — question
 *  difficulty is held constant, so the concordance analysis isolates sensitivity to
 *  answer quality. Clustered samples are not independent; treat the flat agreement
 *  numbers accordingly.
 *
 *  ## Decision rendering
 *
 *  The decision model sees the same evidence the LLM judge sees — the triple, never
 *  the source document — in the judge's own ordering:
 *  `Question: ... / Reference answer: ... / Candidate answer: ...`. The option
 *  descriptions compress the judge rubric's verdict definitions verbatim. Two honest
 *  differences remain: the decision model cannot follow procedural instructions
 *  (item counting, exact-value rules) and `decima-base-clean` truncates state tokens
 *  past 512, so whatever renders last (the candidate answer) is what truncates. Both
 *  effects are measured, not hidden: per-case token counts, truncation flags, and
 *  agreement split by truncation are in the report.
 *
 *  ## Outputs (written to `--out`, default src/test/resources/decisionModel/judge-backtest)
 *
 *    - `sample.json` — frozen input cases with full triples and qwen verdicts; the
 *      immutable basis for human verification and any re-analysis
 *    - `results.json` — per-case probabilities/expected level/latency/truncation plus
 *      all aggregate metrics
 *    - `backtest-report.md` — summary metrics, confusion matrix, within-question
 *      concordance, calibration sketch, truncation analysis, and a per-case section
 *      with full texts for eyeballing
 *
 *  ## Run
 *
 *  From backend/:
 *  {{{
 *    mvn test-compile exec:exec -Dexec.classpathScope=test \
 *      -Dexec.args="-classpath %classpath agentica.decisionModel.DecisionJudgeBacktest [--runs 25] [--target 100] [--model decima-base-clean-int8] [--out src/test/resources/decisionModel/judge-backtest]"
 *  }}}
 */
object DecisionJudgeBacktest
{

    /** Verdict ordering used everywhere: rubric level 0 first, matching [[DecisionKind.Score]] semantics. */
    private val VerdictOrder = Vector("wrong", "partial", "correct")

    /** One located sweep artifact: a questions.json plus its judge provenance. */
    private case class Sweep(run: String, doc: String, provider: String, sessionType: String, questionsPath: Path, judgeModel: String)

    /** One unique (question, answer) pair harvested from the sweeps. */
    private case class Pair(
        doc:         String,
        question:    String,
        category:    String,
        reference:   String,
        answer:      String,
        qwenVerdict: String,
        rationale:   String,
        provider:    String,
        run:         String,
        sessionType: String,
        hash:        String
    )

    /** One scored case: the sampled input plus the decision model's output. */
    private case class ScoredCase(
        id:            String,
        pair:          Pair,
        probabilities: ListMap[String, Double],
        shadowVerdict: String,
        expectedLevel: Double,
        truncated:     Boolean,
        stateTokens:   Int,
        latencyMs:     Long
    )

    /** CLI configuration. */
    private case class Config(runs: Int, target: Int, model: String, out: Path)

    /**
     *  Runs the backtest: scan, harvest, sample, score and report.
     *  Methodology and caveats: see the object Scaladoc.
     *  @param args `--runs N --target N --model folder --out dir` (all optional).
     */
    def main(args: Array[String]): Unit =
    {
        val config = parseArgs(args.toList)
        println(s"config: runs=${config.runs} target=${config.target} model=${config.model} out=${config.out}")

        val sweeps = scanSweeps()
        println(s"scanned ${sweeps.size} sweep artifacts across state+logs trees")
        val qwen = sweeps.filter(_.judgeModel.startsWith("qwen"))
        val allRuns = qwen.map(_.run).distinct.sorted
        val keepRuns = allRuns.takeRight(config.runs).toSet
        val selected = qwen.filter(s => keepRuns(s.run))
        println(s"qwen-judged sweeps: ${qwen.size} across ${allRuns.size} runs; keeping last ${keepRuns.size} runs (${selected.size} sweeps, ${allRuns.filter(keepRuns).headOption.getOrElse("?")} .. ${allRuns.filter(keepRuns).lastOption.getOrElse("?")})")

        val (pairs, conflicts) = harvest(selected)
        val byVerdict = pairs.groupBy(_.qwenVerdict).view.mapValues(_.size).toMap
        println(s"unique (question, answer) pairs: ${pairs.size} — verdicts: $byVerdict; conflicting re-judgments dropped: $conflicts")

        val sample = sampleCases(pairs, config.target)
        val sampleVerdicts = sample.groupBy(_.qwenVerdict).view.mapValues(_.size).toMap
        println(s"sampled ${sample.size} cases — verdicts: $sampleVerdicts")

        val scored = Using.resource(DecisionModel.load(AppDirs.modelsDir.resolve(config.model))) { model =>
            // warmup: first inference pays tokenizer/session lazy-init costs
            val first = sample.head
            (1 to 2).foreach(_ => model.decide(requestOf(first)))
            sample.zipWithIndex.map { case (pair, idx) =>
                if ((idx + 1) % 20 == 0) println(s"  scored ${idx + 1}/${sample.size}")
                scoreOne(model, pair, f"c${idx + 1}%03d")
            }
        }

        Files.createDirectories(config.out)
        writeSample(config.out.resolve("sample.json"), sample)
        writeResults(config.out.resolve("results.json"), scored, config)
        writeReport(config.out.resolve("backtest-report.md"), scored, config, conflicts)
        println(s"artifacts written to ${config.out}")

        val agree = scored.count(c => c.shadowVerdict == c.pair.qwenVerdict)
        println(f"flat agreement: $agree/${scored.size} (${100.0 * agree / scored.size}%.1f%%)")
    }

    /**
     *  Parses CLI arguments into a [[Config]].
     *  @param args Raw CLI arguments.
     *  @return The configuration with defaults applied.
     */
    private def parseArgs(args: List[String]): Config =
    {
        def loop(rest: List[String], runs: Int, target: Int, model: String, out: Path): Config = rest match
        {
            case "--runs" :: n :: tail   => loop(tail, n.toInt, target, model, out)
            case "--target" :: n :: tail => loop(tail, runs, n.toInt, model, out)
            case "--model" :: m :: tail  => loop(tail, runs, target, m, out)
            case "--out" :: p :: tail    => loop(tail, runs, target, model, Path.of(p))
            case Nil                     => Config(runs, target, model, out)
            case other                   => throw new IllegalArgumentException(s"bad arguments: $other")
        }
        loop(args, 25, 100, "decima-base-clean-int8", Path.of("src/test/resources/decisionModel/judge-backtest"))
    }

    /**
     *  Scans both artifact trees for sweep questions files and joins judge provenance
     *  from state-tree manifests (the manifest always lives in the state tree, even
     *  when the questions artifact landed in the logs tree).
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
     *  Lists child directory names of a directory, sorted; empty when the directory is missing.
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
     *  Harvests judged records from sweeps into unique (question, answer) pairs.
     *  Exact duplicates (same document, question, and answer text) count once; when
     *  duplicates carry conflicting verdicts the first-seen verdict wins and the
     *  conflict is counted — it is qwen re-judgment noise, reported as a data-quality note.
     *  @param sweeps Selected qwen-judged sweeps within the run window.
     *  @return Unique pairs plus the number of conflicting duplicate verdicts dropped.
     */
    private def harvest(sweeps: List[Sweep]): (List[Pair], Int) =
    {
        // records carry explicit JSON nulls for absent fields (e.g. judgeRationale),
        // so every optional string goes through null-safe extraction
        def strOr(record: ujson.Value, key: String): String =
            record.obj.get(key).filter(_ != ujson.Null).map(_.str).getOrElse("")
        val seen      = scala.collection.mutable.LinkedHashMap[(String, String, String), Pair]()
        var conflicts = 0
        for (sweep <- sweeps)
        {
            val records = ujson.read(Files.readString(sweep.questionsPath)).arr
            for (rec <- records)
            {
                val obj     = rec.obj
                val verdict = strOr(rec, "verdict")
                val judged  = strOr(rec, "judgeStatus") == "judged"
                val answer  = strOr(rec, "actualAnswer").trim
                if (judged && VerdictOrder.contains(verdict) && answer.nonEmpty)
                {
                    val question = obj("question").str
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
     *  wrong-first then partial then correct (ties by content hash); selection cycles
     *  over questions one pair at a time so every question contributes equally and
     *  scarce minority verdicts surface first.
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
     *  Renders the eval judgment triple as decision state, in the judge's own ordering.
     *  @param p The case pair.
     *  @return The decision state text.
     */
    private def renderState(p: Pair): String =
        s"Question: ${p.question}\nReference answer: ${p.reference}\nCandidate answer: ${p.answer}"

    /**
     *  Builds the score-3 decision request for a case. The question and option
     *  descriptions compress the LLM judge rubric's verdict definitions; the model
     *  sees the same evidence the judge sees, never the source document.
     *  @param p The case pair.
     *  @return The decision request.
     */
    private def requestOf(p: Pair): DecisionRequest =
        DecisionRequest(
            kind     = DecisionKind.Score,
            state    = renderState(p),
            question = "Compare the candidate answer to the reference answer for the question. Judge factual correctness and completeness by meaning, not exact wording. Which verdict applies?",
            options  = List(
                DecisionOption("wrong",   "Wrong: the central conclusion is incorrect or contradicted, or the question is not answered."),
                DecisionOption("partial", "Partial: the central answer is correct, but an essential fact is missing or an additional substantive claim is unsupported or contradicted."),
                DecisionOption("correct", "Correct: all essential facts are satisfied, with no substantive unsupported or contradictory claims.")
            )
        )

    /**
     *  Scores one case with the decision model.
     *  @param model The loaded model.
     *  @param p     The case pair.
     *  @param id    Stable case id.
     *  @return The scored case.
     */
    private def scoreOne(model: DecisionModel, p: Pair, id: String): ScoredCase =
    {
        val request = requestOf(p)
        val result  = model.decide(request)
        // same-package access: exact state token count for the truncation analysis
        val stateTokens = model.tokenizer.encode(renderState(p)).getIds.length
        ScoredCase(
            id            = id,
            pair          = p,
            probabilities = result.probabilities,
            shadowVerdict = result.winner,
            expectedLevel = result.expectedLevel.getOrElse(0.0),
            truncated     = result.truncated,
            stateTokens   = stateTokens,
            latencyMs     = result.latencyMs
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
     *  Cohen's kappa for two raters over the same cases.
     *  @param pairs  `(reference, predicted)` label pairs.
     *  @param labels Full label set, used for the chance-agreement term.
     *  @return Kappa in `[-1, 1]`.
     */
    private def cohensKappa(pairs: List[(String, String)], labels: Vector[String]): Double =
    {
        val n = pairs.size.toDouble
        val po = pairs.count((a, b) => a == b) / n
        val pe = labels.map { l =>
            val refCount  = pairs.count(_._1 == l) / n
            val predCount = pairs.count(_._2 == l) / n
            refCount * predCount
        }.sum
        if (pe >= 1.0) 1.0 else (po - pe) / (1.0 - pe)
    }

    /**
     *  Nearest-rank percentile of latency samples.
     *  @param samples Latency samples in any order.
     *  @param p       Percentile fraction in `[0, 1]`.
     *  @return The percentile value in milliseconds.
     */
    private def percentile(samples: Vector[Long], p: Double): Long =
        samples.sorted.apply(math.min(samples.size - 1, (p * samples.size).toInt))

    /** Aggregate metrics over the scored cases, shared by the JSON and markdown writers. */
    private case class Metrics(
        agreement:      Double,
        kappa:          Double,
        confusion:      Map[(String, String), Int],
        recall:         Map[String, (Int, Int)],
        precision:      Map[String, (Int, Int)],
        meanExpected:   Map[String, Double],
        concordant:     Int,
        discordant:     Int,
        tied:           Int,
        truncationRate: Double,
        agreeTrunc:     (Int, Int),
        agreeFull:      (Int, Int),
        latencies:      Vector[Long]
    )

    /**
     *  Computes all aggregate metrics: agreement, kappa, confusion, per-class recall and
     *  precision, calibration sketch, within-question concordance and truncation splits.
     *  @param cases Scored cases.
     *  @return The metrics bundle.
     */
    private def metricsOf(cases: List[ScoredCase]): Metrics =
    {
        val pairs    = cases.map(c => (c.pair.qwenVerdict, c.shadowVerdict))
        val confusion = pairs.groupBy(identity).view.mapValues(_.size).toMap
        val recall = VerdictOrder.map { v =>
            v -> (cases.count(c => c.pair.qwenVerdict == v && c.shadowVerdict == v), cases.count(_.pair.qwenVerdict == v))
        }.toMap
        val precision = VerdictOrder.map { v =>
            v -> (cases.count(c => c.pair.qwenVerdict == v && c.shadowVerdict == v), cases.count(_.shadowVerdict == v))
        }.toMap
        val meanExpected = VerdictOrder.map { v =>
            val group = cases.filter(_.pair.qwenVerdict == v)
            v -> (if (group.isEmpty) 0.0 else group.map(_.expectedLevel).sum / group.size)
        }.toMap

        // within-question concordance: for case pairs sharing a question whose qwen
        // verdicts differ, does the shadow expected-level ordering agree?
        var concordant = 0; var discordant = 0; var tied = 0
        val byQuestion = cases.groupBy(c => (c.pair.doc, c.pair.question))
        for ((_, group) <- byQuestion; a <- group; b <- group if a.id < b.id)
        {
            val qa = VerdictOrder.indexOf(a.pair.qwenVerdict)
            val qb = VerdictOrder.indexOf(b.pair.qwenVerdict)
            if (qa != qb)
            {
                val qwenOrder  = qa.compare(qb)
                val shadowDiff = a.expectedLevel - b.expectedLevel
                if (math.abs(shadowDiff) < 0.02) tied += 1
                // concordant when the shadow ordering matches the qwen ordering:
                // the case qwen scored worse also has the lower shadow expected level
                else if ((qwenOrder < 0 && a.expectedLevel < b.expectedLevel) || (qwenOrder > 0 && a.expectedLevel > b.expectedLevel)) concordant += 1
                else discordant += 1
            }
        }

        val truncated = cases.filter(_.truncated)
        val full      = cases.filterNot(_.truncated)
        Metrics(
            agreement      = cases.count(c => c.pair.qwenVerdict == c.shadowVerdict).toDouble / cases.size,
            kappa          = cohensKappa(pairs, VerdictOrder),
            confusion      = confusion,
            recall         = recall,
            precision      = precision,
            meanExpected   = meanExpected,
            concordant     = concordant,
            discordant     = discordant,
            tied           = tied,
            truncationRate = truncated.size.toDouble / cases.size,
            agreeTrunc     = (truncated.count(c => c.pair.qwenVerdict == c.shadowVerdict), truncated.size),
            agreeFull      = (full.count(c => c.pair.qwenVerdict == c.shadowVerdict), full.size),
            latencies      = cases.map(_.latencyMs).toVector
        )
    }

    /**
     *  Writes the frozen input sample — the immutable basis for human verification.
     *  @param path   Output path.
     *  @param sample Sampled pairs in selection order.
     */
    private def writeSample(path: Path, sample: List[Pair]): Unit =
    {
        val json = ujson.Obj(
            "frozen"    -> java.time.Instant.now().toString,
            "caseCount" -> sample.size,
            "cases"     -> ujson.Arr(sample.zipWithIndex.map { case (p, idx) =>
                ujson.Obj(
                    "id"             -> f"c${idx + 1}%03d",
                    "document"       -> p.doc,
                    "question"       -> p.question,
                    "category"       -> p.category,
                    "referenceAnswer" -> p.reference,
                    "actualAnswer"   -> p.answer,
                    "qwenVerdict"    -> p.qwenVerdict,
                    "qwenRationale"  -> p.rationale,
                    "provider"       -> p.provider,
                    "run"            -> p.run,
                    "sessionType"    -> p.sessionType
                )
            }: _*)
        )
        Files.writeString(path, ujson.write(json, indent = 2), StandardCharsets.UTF_8)
    }

    /**
     *  Writes machine-readable results with per-case detail and aggregate metrics.
     *  @param path   Output path.
     *  @param cases  Scored cases.
     *  @param config Run configuration.
     */
    private def writeResults(path: Path, cases: List[ScoredCase], config: Config): Unit =
    {
        val m = metricsOf(cases)
        val json = ujson.Obj(
            "model"   -> config.model,
            "config"  -> ujson.Obj("runs" -> config.runs, "target" -> config.target),
            "metrics" -> ujson.Obj(
                "agreement"      -> m.agreement,
                "cohensKappa"    -> m.kappa,
                "truncationRate" -> m.truncationRate,
                "concordance"    -> ujson.Obj("concordant" -> m.concordant, "discordant" -> m.discordant, "tied" -> m.tied),
                "latencyP50"     -> percentile(m.latencies, 0.5),
                "latencyP95"     -> percentile(m.latencies, 0.95)
            ),
            "cases" -> ujson.Arr(cases.map { c =>
                ujson.Obj(
                    "id"            -> c.id,
                    "document"      -> c.pair.doc,
                    "question"      -> c.pair.question,
                    "category"      -> c.pair.category,
                    "qwenVerdict"   -> c.pair.qwenVerdict,
                    "shadowVerdict" -> c.shadowVerdict,
                    "probabilities" -> ujson.Obj.from(c.probabilities.toList.map((k, v) => k -> ujson.Num(v))),
                    "expectedLevel" -> c.expectedLevel,
                    "truncated"     -> c.truncated,
                    "stateTokens"   -> c.stateTokens,
                    "latencyMs"     -> c.latencyMs,
                    "referenceAnswer" -> c.pair.reference,
                    "actualAnswer"  -> c.pair.answer,
                    "qwenRationale" -> c.pair.rationale,
                    "provider"      -> c.pair.provider,
                    "run"           -> c.pair.run,
                    "sessionType"   -> c.pair.sessionType
                )
            }: _*)
        )
        Files.writeString(path, ujson.write(json, indent = 2), StandardCharsets.UTF_8)
    }

    /**
     *  Writes the human-readable backtest report, including the per-case section used
     *  for manual verification.
     *  @param path      Output path.
     *  @param cases     Scored cases.
     *  @param config    Run configuration.
     *  @param conflicts Count of conflicting duplicate verdicts dropped during harvest.
     */
    private def writeReport(path: Path, cases: List[ScoredCase], config: Config, conflicts: Int): Unit =
    {
        val m  = metricsOf(cases)
        val sb = new StringBuilder
        sb.append("# Decision-judge backtest\n\n")
        sb.append(s"Model: `${config.model}` — ${cases.size} cases, last ${config.runs} qwen-judged runs.\n\n")
        sb.append("Methodology and caveats: see the `DecisionJudgeBacktest` Scaladoc. ")
        sb.append("Key caveats: clustered samples (repeated questions) are not independent; ")
        sb.append("agreement is measured against the qwen judge, which is itself noisy ")
        sb.append(s"($conflicts conflicting re-judgments of identical answers were found in the source data).\n\n")

        sb.append("## Headline metrics\n\n")
        sb.append(f"| metric | value |\n|---|---|\n")
        sb.append(f"| flat agreement | ${m.agreement * 100}%.1f%% |\n")
        sb.append(f"| Cohen's kappa | ${m.kappa}%.3f |\n")
        sb.append(f"| truncation rate | ${m.truncationRate * 100}%.1f%% |\n")
        sb.append(f"| latency p50 / p95 | ${percentile(m.latencies, 0.5)}ms / ${percentile(m.latencies, 0.95)}ms |\n")
        val (ct, tt) = m.agreeTrunc; val (cf, tf) = m.agreeFull
        sb.append(f"| agreement on truncated / full inputs | $ct/$tt vs $cf/$tf |\n\n")

        sb.append("## Confusion matrix (rows: qwen, columns: shadow)\n\n")
        sb.append("| | " + VerdictOrder.mkString(" | ") + " | recall |\n|---|---|---|---|\n")
        for (qv <- VerdictOrder)
        {
            val row = VerdictOrder.map(sv => m.confusion.getOrElse((qv, sv), 0))
            val (hits, total) = m.recall(qv)
            sb.append(s"| **$qv** | ${row.mkString(" | ")} | $hits/$total |\n")
        }
        sb.append("\nPrecision per shadow verdict: ")
        sb.append(VerdictOrder.map { v => val (h, t) = m.precision(v); s"$v $h/$t" }.mkString(", "))
        sb.append("\n\n")

        sb.append("## Calibration sketch: mean shadow expected level (0=wrong .. 2=correct) by qwen verdict\n\n")
        sb.append("| qwen verdict | mean expected level |\n|---|---|\n")
        for (v <- VerdictOrder) sb.append(f"| $v | ${m.meanExpected(v)}%.3f |\n")
        sb.append("\nMonotone increase wrong < partial < correct is the minimum sanity bar.\n\n")

        val concTotal = m.concordant + m.discordant + m.tied
        sb.append("## Within-question concordance\n\n")
        sb.append(s"Pairs of cases sharing a question but differing in qwen verdict: $concTotal. ")
        sb.append(s"Concordant (shadow ordering agrees): ${m.concordant}; discordant: ${m.discordant}; tied (|Δlevel| < 0.02): ${m.tied}. ")
        sb.append("Question difficulty is held constant within each pair, so this isolates sensitivity to answer quality.\n\n")

        sb.append("## Per-case results\n\n")
        sb.append("| id | document | category | qwen | shadow | p(wrong) | p(partial) | p(correct) | trunc | tokens | ms |\n")
        sb.append("|---|---|---|---|---|---|---|---|---|---|---|\n")
        for (c <- cases)
        {
            val pw = c.probabilities.getOrElse("wrong", 0.0)
            val pp = c.probabilities.getOrElse("partial", 0.0)
            val pc = c.probabilities.getOrElse("correct", 0.0)
            val marker = if (c.shadowVerdict == c.pair.qwenVerdict) "" else " **✗**"
            sb.append(f"| ${c.id} | ${c.pair.doc.take(20)} | ${c.pair.category} | ${c.pair.qwenVerdict} | ${c.shadowVerdict}$marker | $pw%.2f | $pp%.2f | $pc%.2f | ${if (c.truncated) "yes" else ""} | ${c.stateTokens} | ${c.latencyMs} |\n")
        }
        sb.append("\n## Case details for manual verification\n\n")
        for (c <- cases)
        {
            sb.append(s"### ${c.id} — qwen: ${c.pair.qwenVerdict}, shadow: ${c.shadowVerdict}\n\n")
            sb.append(s"**Question** (${c.pair.doc}, ${c.pair.category}, provider ${c.pair.provider}): ${c.pair.question}\n\n")
            sb.append(s"**Reference answer**: ${c.pair.reference}\n\n")
            sb.append(s"**Candidate answer**: ${c.pair.answer}\n\n")
            sb.append(s"**Qwen rationale**: ${c.pair.rationale}\n\n")
            sb.append(f"**Shadow probabilities**: wrong=${c.probabilities.getOrElse("wrong", 0.0)}%.3f partial=${c.probabilities.getOrElse("partial", 0.0)}%.3f correct=${c.probabilities.getOrElse("correct", 0.0)}%.3f; expected level ${c.expectedLevel}%.3f; truncated=${c.truncated}\n\n")
        }
        Files.writeString(path, sb.toString, StandardCharsets.UTF_8)
    }
}
