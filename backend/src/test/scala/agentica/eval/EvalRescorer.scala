package agentica.eval

import agentica.llm.OpenAIProvider
import agentica.platform.AppDirs
import ujson.{Arr, Bool, Null, Num, Obj, Str}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.URI
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.time.Instant
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 *  Re-scores persisted eval answers with an LLM judge, without re-running answer
 *  generation. Two modes:
 *
 *    Repair (default): re-judges answers whose judge call failed or was disabled
 *      (`judgeStatus` = `judge-timeout`/`judge-error`/`disabled`) and whose agent
 *      turn completed (`status` = `answered`). Updates `questions.json` and
 *      `summary.json` in place; originals are backed up to `.bak` (kept from the
 *      first repair run only). The previous verdict is appended to a
 *      `judgeHistory` array per question before the canonical fields are
 *      overwritten.
 *
 *    Compare (`--label=<name>`): re-scores every `answered` question and writes
 *      side-by-side `questions.<label>.json` / `summary.<label>.json` next to the
 *      canonical files, which are left untouched. Use this to compare judge
 *      prompt/model/prompt-rubric variants against an existing baseline.
 *
 *    `--rejudge-answered` rejudges every answered entry in place, and
 *    `--refresh-references` reloads `referenceAnswer`/`referenceCitations` from
 *    the matching `.eval.json` before judging. When reference citations are
 *    present, the judge returns a separate citation verdict and rationale.
 *
 *  Usage:
 *    RESCORE_ARGS="latest" mvn test -Dsuites=agentica.eval.EvalRescorerSuite
 *    RESCORE_ARGS="/abs/path/doc-eval-YYYYMMDD-HHMMSS --dry-run" \
 *        mvn test -Dsuites=agentica.eval.EvalRescorerSuite
 *    RESCORE_ARGS="latest --label=gptoss-v2 --judge-model=google/gemma-4-12b" \
 *        mvn test -Dsuites=agentica.eval.EvalRescorerSuite
 *
 *  Arguments:
 *    <runDir|latest>      State run directory under `AppDirs.evalsDir`, its
 *                         parallel artifact directory under `AppDirs.logsDir`,
 *                         or `latest` (most recent state `doc-eval-*`). Required, first.
 *                         New-run artifacts are read from the logs tree; legacy
 *                         state-tree artifacts remain supported.
 *    --dry-run            List eligible answers per sweep; do not call the judge
 *                         or write files.
 *    --label=<name>       Compare mode: write `questions.<name>.json` and
 *                         `summary.<name>.json`; canonical files untouched.
 *    --rejudge-answered   Repair mode override: rejudge every answered entry in
 *                         place instead of only failed/disabled entries.
 *    --refresh-references Refresh `referenceAnswer` and `referenceCitations` from
 *                         the matching `.eval.json` question set before judging.
 *    --rejudge-citation-noncorrect
 *                         Rejudge only citation fields for answered entries whose
 *                         citation verdict is not `correct`; factual fields stay untouched.
 *    --judge-url=<url>    Judge base URL override (default: judgeBaseURL from
 *                         `eval-config.json`, falling back to `llmBaseURL`).
 *    --judge-model=<id>   Judge model override (default: judgeModel from config,
 *                         falling back to `llmModel`).
 *    --judge-timeout-ms=<n>  Per-answer judge timeout (default 180000).
 *
 *  Before re-scoring, a pre-flight `GET <judge-url>/models` verifies the judge
 *  endpoint is reachable and serves the configured model; the run aborts on
 *  connection failure or model-id mismatch.
 *
 *  Re-judged entries are stamped `"rejudged": true`, `"rejudgeModel"`, and
 *  `"rejudgedAt"` so reports can distinguish them from same-run verdicts.
 */
object EvalRescorer
{
    /** Default per-answer judge call timeout. */
    private val DefaultJudgeTimeoutMs: Long = EvalHarness.JudgeTimeoutMs

    /**
     *  Parsed command line.
     *  @param runDir      Eval run directory to process.
     *  @param label       Compare-mode label; `None` selects repair mode.
     *  @param judgeURL    Optional judge endpoint override.
     *  @param judgeModel  Optional judge model override.
     *  @param judgeTimeoutMs    Per-answer judge call timeout.
     *  @param dryRun            When true, only report eligibility without judging or writing.
     *  @param rejudgeAnswered   When true, rejudge every answered entry in place.
     *  @param refreshReferences When true, refresh references from the matching eval JSON.
     *  @param citationNonCorrect When true, rejudge only citation fields for non-correct citations.
     */
    private case class Cli(
        runDir:               Path,
        label:                Option[String],
        judgeURL:             Option[String],
        judgeModel:           Option[String],
        judgeTimeoutMs:       Long,
        dryRun:               Boolean,
        rejudgeAnswered:      Boolean,
        refreshReferences:    Boolean,
        citationNonCorrect:   Boolean
    )

    /**
     *  Prints `msg` plus usage text to stderr and throws [[IllegalArgumentException]].
     *  @param msg  Description of the invalid invocation or failed precondition.
     */
    private def usage(msg: String): Nothing =
        throw IllegalArgumentException(
            s"$msg\n\nUsage: EvalRescorer <runDir|latest> [--dry-run] [--label=<name>]\n" +
            "                    [--rejudge-answered] [--refresh-references]\n" +
            "                    [--rejudge-citation-noncorrect]\n" +
            "                    [--judge-url=<url>] [--judge-model=<id>] [--judge-timeout-ms=<n>]")

    /**
     *  Program entry point — exits with [[run]]'s return code.
     */
    def main(args: Array[String]): Unit = sys.exit(run(args.toList))

    /**
     *  Parses arguments, resolves the judge provider, runs the endpoint/model
     *  pre-flight, then processes every canonical `questions.json` in the run's
     *  logs artifact tree or legacy state tree.
     *  Callable from both [[main]] and [[EvalRescorerSuite]] without terminating
     *  the host JVM.
     *
     *  @param args  Command-line tokens (run dir first, then `--flags`).
     *  @return      0 on success.
     */
    def run(args: List[String]): Int =
    {
        val positional = args.filterNot(_.startsWith("--"))
        val flags      = args.filter(_.startsWith("--")).toList
        if (positional.isEmpty) usage("run directory (or 'latest') required")

        val runDir = positional.head match
        {
            case "latest" => latestRunDir()
            case p        => Paths.get(p)
        }
        if (!Files.isDirectory(runDir)) usage(s"not a directory: $runDir")

        val cli = Cli(
            runDir            = runDir,
            label             = flagValue(flags, "--label"),
            judgeURL          = flagValue(flags, "--judge-url"),
            judgeModel        = flagValue(flags, "--judge-model"),
            judgeTimeoutMs    = flagValue(flags, "--judge-timeout-ms").map(_.toLong).getOrElse(DefaultJudgeTimeoutMs),
            dryRun            = flags.contains("--dry-run"),
            rejudgeAnswered   = flags.contains("--rejudge-answered"),
            refreshReferences = flags.contains("--refresh-references"),
            citationNonCorrect = flags.contains("--rejudge-citation-noncorrect")
        )

        // Judge endpoint/model: CLI overrides > config judge fields > primary LLM fields.
        val configs = EvalConfig.resolve()
            .getOrElse(usage("no eval config found (DOC_EVAL_CONFIG / eval-config.json)"))
        val cfg       = configs.head
        val judgeURL  = cli.judgeURL.orElse(cfg.judgeBaseURL).getOrElse(cfg.llmBaseURL)
        val judgeModel = cli.judgeModel.orElse(cfg.judgeModel).getOrElse(cfg.llmModel)

        val questionFiles = questionFilesFor(runDir)
        if (questionFiles.isEmpty) { println(s"No questions.json files under $runDir or its eval artifact tree"); return 1 }

        println(s"Run dir:  $runDir")
        println(s"Judge:    $judgeURL  model=$judgeModel")
        val modeLabel =
            if (cli.dryRun) "dry-run"
            else if (cli.citationNonCorrect) "rejudge-citation-noncorrect"
            else cli.label.map(l => s"compare ($l)").getOrElse(if (cli.rejudgeAnswered) "rejudge-answered" else "repair")
        println(s"Mode:     $modeLabel${if (cli.refreshReferences) " + refresh-references" else ""}\n")
        reportEligibility(questionFiles, cli)
        if (cli.dryRun) { println("\nDone."); return 0 }

        preflight(judgeURL, judgeModel)
        val provider = OpenAIProvider(
            baseURL               = judgeURL,
            modelName             = judgeModel,
            apiKey                = cfg.judgeAPIKey.getOrElse(cfg.llmAPIKey),
            requestTimeoutSeconds = (cli.judgeTimeoutMs / 1000).toInt.max(1),
            temperature           = cfg.temperature,
            reasoningEffort       = Some(EvalHarness.JudgeReasoningEffort)
        )
        println("Grounded judging: sweep Markdown will be passed as evidence when within budget")

        for qf <- questionFiles do rescoreSweep(qf, provider, judgeModel, cli)

        println("\nDone.")
        0
    }

    /** Extracts the value of a `--key=value` flag. */
    private def flagValue(flags: List[String], key: String): Option[String] =
        flags.collectFirst { case f if f.startsWith(s"$key=") => f.drop(key.length + 1) }

    /**
     *  Returns the per-run artifact tree corresponding to a state eval directory.
     *
     *  New runs write questions, summaries, and traces under
     *  `AppDirs.logsDir/<run-id>` while legacy runs keep them inside the state
     *  tree. Passing the logs run directory itself is accepted as well.
     *
     *  @param runDir  State run directory or its logs counterpart.
     *  @return        Artifact root for the same run id.
     */
    private def artifactRunDir(runDir: Path): Path =
    {
        val normalized = runDir.toAbsolutePath.normalize()
        if (normalized.getParent == AppDirs.logsDir.toAbsolutePath.normalize()) normalized
        else AppDirs.logsDir.resolve(normalized.getFileName.toString)
    }

    /**
     *  Stable document/provider/session key for a `questions.json` path.
     *  @param questionsFile  Sweep questions file.
     *  @return               Relative sweep identity independent of state-vs-logs root.
     */
    private def sweepKey(questionsFile: Path): String =
    {
        val session  = questionsFile.getParent
        val provider = Option(session).map(_.getParent).orNull
        val doc      = Option(provider).map(_.getParent).orNull
        if (doc == null) session.getFileName.toString
        else s"${doc.getFileName}/${provider.getFileName}/${session.getFileName}"
    }

    /**
     *  Finds canonical `questions.json` files in both the new logs artifact tree
     *  and the legacy state tree, preferring the artifact copy when both exist.
     *  @param runDir  State run directory or its logs counterpart.
     *  @return        Canonical sweep files in deterministic order.
     */
    private def questionFilesFor(runDir: Path): List[Path] =
    {
        val artifactRoot = artifactRunDir(runDir)
        val roots = List(artifactRoot, runDir.toAbsolutePath.normalize()).distinct.filter(Files.isDirectory(_))
        val found = roots.flatMap { root =>
            scala.util.Using.resource(Files.walk(root)) { stream =>
                stream.iterator().asScala
                    .filter(p => Files.isRegularFile(p) && p.getFileName.toString == "questions.json")
                    .toList
            }
        }
        found.groupBy(sweepKey).toList.sortBy(_._1).map { case (_, paths) => paths.head }
    }

    /** Returns the most recently modified `doc-eval-*` directory under [[AppDirs.evalsDir]]. */
    private def latestRunDir(): Path =
        Files.list(AppDirs.evalsDir).iterator().asScala
            .filter(p => Files.isDirectory(p) && p.getFileName.toString.startsWith("doc-eval-"))
            .toList
            .sortBy(p => Files.getLastModifiedTime(p).toMillis)
            .lastOption
            .getOrElse(usage(s"no doc-eval-* directories under ${AppDirs.evalsDir}"))

    /**
     *  Pre-flight check: the judge endpoint must respond and list the configured
     *  model id. Aborts on connection failure or model mismatch — in both cases
     *  nothing would be judged anyway.
     */
    private def preflight(baseURL: String, model: String): Unit =
    {
        val url = baseURL.stripSuffix("/") match
        {
            case b if b.endsWith("/v1") => s"$b/models"
            case b                      => s"$b/v1/models"
        }
        try
        {
            val resp = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString())
            if (resp.statusCode() != 200)
                usage(s"judge endpoint $url returned HTTP ${resp.statusCode()}")
            val ids = ujson.read(resp.body()).obj.get("data")
                .map(_.arr.map(_("id").str).toList).getOrElse(Nil)
            if (!ids.contains(model))
                usage(s"judge model '$model' not served by $url — available: ${ids.mkString(", ")}")
            println(s"Pre-flight OK: $model served by $baseURL")
        }
        catch { case NonFatal(t) => usage(s"judge endpoint unreachable: $url (${t.getMessage})") }
    }

    /**
     *  Prints how many answers per sweep would be re-judged under the current mode.
     *
     *  @param questionFiles  Canonical `questions.json` files discovered for the run.
     *  @param cli            Parsed options (mode depends on `label`).
     */
    private def reportEligibility(questionFiles: List[Path], cli: Cli): Unit =
    {
        for qf <- questionFiles do
        {
            val entries  = ujson.read(Files.readString(qf)).arr.toList
            val eligible = entries.count(isEligible(_, cli))
            println(s"${runDirRelative(cli.runDir, qf.getParent)}: $eligible/${entries.size} answers to re-judge")
        }
    }

    /** Returns whether one persisted answer is selected for judging under the current mode. */
    private def isEligible(entry: ujson.Value, cli: Cli): Boolean =
        if (cli.citationNonCorrect)
            entry("status").str == "answered" &&
                entry.obj.get("referenceCitations").exists(_.arr.nonEmpty) &&
                !entry.obj.get("citationVerdict").collect { case Str(s) => s }.contains("correct")
        else
            entry("status").str == "answered" &&
                (cli.label.isDefined || cli.rejudgeAnswered ||
                    Set("judge-timeout", "judge-error", "disabled").contains(entry("judgeStatus").str))

    /**
     *  Loads the updated `.eval.json` question set matching a sweep's document folder.
     *
     *  @param questionsFile  Sweep questions file under `<run>/<doc>/<provider>/<session>/`.
     *  @return               Question text -> [[EvalQuestion]] map, or empty when absent.
     */
    private def loadReferenceQuestions(questionsFile: Path): Map[String, EvalQuestion] =
    {
        val docName = Option(questionsFile.getParent)
            .flatMap(p => Option(p.getParent))
            .flatMap(p => Option(p.getParent))
            .map(_.getFileName.toString)
            .getOrElse("")
        val resourceDir = Option(getClass.getResource("/eval")).map(url => Paths.get(url.toURI))
        val questionSet = resourceDir.map(_.resolve(s"$docName.eval.json")).filter(Files.isRegularFile(_))
        questionSet match
        {
            case Some(file) => EvalHarness.loadQuestions(file).map(q => q.question -> q).toMap
            case None       => Map.empty
        }
    }

    /**
     *  Resolves the document Markdown for one sweep as grounding evidence.
     *
     *  New runs keep the sweep workspace (and its `<document>.md`) in the state tree
     *  while `questions.json` lives in the logs artifact tree, so the artifact path is
     *  mirrored onto `AppDirs.evalsDir`; legacy runs keep both in the same directory.
     *  Evidence larger than the harness budget falls back to reference-only judging,
     *  matching the sweep behavior.
     *
     *  @param artifactSweepDir  Directory containing the sweep's `questions.json`.
     *  @param sweep             Display name used in log lines.
     *  @return                  Markdown evidence when exactly within budget; None otherwise.
     */
    private def sweepEvidence(artifactSweepDir: Path, sweep: String): Option[String] =
    {
        val normalized  = artifactSweepDir.toAbsolutePath.normalize()
        val logsRoot    = AppDirs.logsDir.toAbsolutePath.normalize()
        val stateMirror =
            if (normalized.startsWith(logsRoot))
                Some(AppDirs.evalsDir.resolve(logsRoot.relativize(normalized)))
            else None
        val candidates = (List(normalized) ++ stateMirror.toList).distinct.filter(Files.isDirectory(_))
        val mdFile = candidates.flatMap { dir =>
            scala.util.Using.resource(Files.list(dir)) { stream =>
                stream.iterator().asScala
                    .filter(f => Files.isRegularFile(f) && f.getFileName.toString.endsWith(".md"))
                    .toList
            }
        }.headOption
        mdFile match
        {
            case None =>
                println(s"  grounded: no Markdown found for $sweep — judging reference-only")
                None
            case Some(f) =>
                val md = Files.readString(f)
                if (md.length <= EvalHarness.GroundedJudgeMaxEvidenceChars) Some(md)
                else
                {
                    println(s"  grounded: Markdown is ${md.length} chars, exceeding the evidence budget — judging reference-only")
                    None
                }
        }
    }

    /**
     *  Re-scores one sweep's `questions.json`.
     *
     *  In repair mode, only answered questions with failed judge calls are
     *  re-scored and the canonical files are updated in place (`.bak` preserved).
     *  `--rejudge-answered` extends repair mode to every answered entry.
     *  In compare mode, every answered question is re-scored into
     *  `questions.<label>.json` / `summary.<label>.json`.
     *
     *  @param questionsFile  Path to the sweep's `questions.json`.
     *  @param provider       Judge LLM provider.
     *  @param judgeModel     Judge model id, stamped on re-scored entries.
     *  @param cli            Parsed options.
     */
    private def rescoreSweep(questionsFile: Path, provider: OpenAIProvider,
                             judgeModel: String, cli: Cli): Unit =
    {
        val dir      = questionsFile.getParent
        val sweep    = runDirRelative(cli.runDir, dir)
        val entries  = ujson.read(Files.readString(questionsFile)).arr.toList

        val referenceMap =
            if (cli.refreshReferences)
            {
                val refs = loadReferenceQuestions(questionsFile)
                if (refs.isEmpty)
                    throw IllegalArgumentException(s"No matching .eval.json question set found for $sweep")
                refs
            }
            else Map.empty[String, EvalQuestion]

        val eligible = entries.filter(isEligible(_, cli))
        println(s"$sweep: ${eligible.size}/${entries.size} answers to re-judge")
        if (eligible.isEmpty || cli.dryRun) return
        val evidence = sweepEvidence(dir, sweep)

        val now  = Instant.now().toString
        val out  = Arr()
        var done = 0
        entries.foreach { e =>
            val o = Obj.from(e.obj)
            referenceMap.get(o("question").str).foreach { rq =>
                if (rq.id.nonEmpty) o("id") = Str(rq.id)
                o("referenceAnswer")    = Str(rq.referenceAnswer)
                o("referenceCitations") = Arr.from(rq.referenceCitations.map(Str(_)))
            }
            val isEligibleEntry = isEligible(e, cli)
            if (isEligibleEntry)
            {
                val refCitations = o.obj.get("referenceCitations").map(_.arr.map(_.str).toList).getOrElse(Nil)
                val outcome = EvalHarness.judgeAnswer(
                    o("question").str, o("referenceAnswer").str, o("actualAnswer").str,
                    provider, cli.judgeTimeoutMs, evidence, refCitations)
                done += 1
                val verdict = outcome.verdict
                val citationVerdict = outcome.citationVerdict
                val citationRationale = outcome.citationRationale.getOrElse("")
                println(s"  [$done/${eligible.size}] ${outcome.status.label} ${verdict.map(_.label).getOrElse("-")} " +
                    s"citation=${citationVerdict.map(_.label).getOrElse("-")} — ${o("question").str.take(70)}")

                val updateCitation = !cli.citationNonCorrect || citationVerdict.isDefined
                if (updateCitation)
                {
                    // Preserve the previous canonical judgement in history before overwriting.
                    val history = o.obj.get("judgeHistory")
                        .map(_.arr)
                        .getOrElse(scala.collection.mutable.ArrayBuffer.empty[ujson.Value])
                    history += Obj(
                        "timestamp"          -> Str(now),
                        "judgeModel"         -> Str(o.obj.get("rejudgeModel").map(_.str).getOrElse("original")),
                        "verdict"            -> o.obj.getOrElse("verdict", Null),
                        "judgeScore"         -> o.obj.getOrElse("judgeScore", Num(0)),
                        "judgeRationale"     -> Str(o("judgeRationale").str),
                        "judgeStatus"        -> Str(o("judgeStatus").str),
                        "citationVerdict"    -> o.obj.getOrElse("citationVerdict", Null),
                        "citationScore"      -> o.obj.getOrElse("citationScore", Num(0)),
                        "citationRationale"  -> o.obj.getOrElse("citationRationale", Str(""))
                    )
                    o("judgeHistory")       = Arr.from(history)
                    o("referenceCitations") = Arr.from(refCitations.map(Str(_)))
                    o("citedCitations")     = Arr.from(EvalHarness.extractAnswerCitations(o("actualAnswer").str).map(Str(_)))
                    o("citationVerdict")    = citationVerdict.map(v => Str(v.label)).getOrElse(Null)
                    o("citationScore")      = Num(citationVerdict.map(JudgeVerdict.score).getOrElse(0.0))
                    o("citationRationale")  = Str(citationRationale)
                    if (!cli.citationNonCorrect)
                    {
                        o("verdict")        = verdict.map(v => Str(v.label)).getOrElse(Null)
                        o("judgeScore")     = Num(verdict.map(JudgeVerdict.score).getOrElse(0.0))
                        o("judgeRationale") = Str(outcome.rationale)
                        o("judgeStatus")    = Str(outcome.status.label)
                        o("judgeAttempts")  = Num(outcome.attempts)
                    }
                    o("rejudged")       = Bool(true)
                    o("rejudgeModel")   = Str(judgeModel)
                    o("rejudgedAt")     = Str(now)
                }
                else
                    println(s"  citation rejudge failed for ${o("question").str.take(70)} — keeping previous verdict")
            }
            out.value += o
        }

        val (qOut, sOut) = cli.label match
        {
            case Some(l) => (dir.resolve(s"questions.$l.json"), dir.resolve(s"summary.$l.json"))
            case None    =>
                backupOnce(questionsFile)
                val sp = dir.resolve("summary.json"); if (Files.exists(sp)) backupOnce(sp)
                (questionsFile, sp)
        }
        Files.writeString(qOut, out.render(indent = 2))
        updateSummary(sOut, dir.resolve("summary.json"), out.value.toList, judgeModel, cli.label, now)

        // Report before/after for repair mode.
        if (cli.label.isEmpty)
        {
            val judged = out.value.toList.filter(_("judgeStatus").str == "judged")
            val avg = if (judged.isEmpty) 0.0 else judged.map(_("judgeScore").num).sum / judged.length
            val cJudged = out.value.toList.filter(_.obj.get("citationVerdict").exists {
                case Str(_) => true
                case _      => false
            })
            val cAvg = if (cJudged.isEmpty) 0.0 else cJudged.map(_("citationScore").num).sum / cJudged.length
            println(f"  -> $sweep averageJudgeScore = $avg%.3f (${judged.size}/${out.value.size} judged), " +
                f"averageCitationScore = $cAvg%.3f (${cJudged.size}/${out.value.size} cited)")
        }
    }

    /** Copies `p` to `p.bak` only when no `.bak` exists — preserves the true original. */
    private def backupOnce(p: Path): Unit =
    {
        val bak = p.resolveSibling(p.getFileName.toString + ".bak")
        if (!Files.exists(bak)) Files.copy(p, bak, StandardCopyOption.COPY_ATTRIBUTES)
    }

    /**
     *  Writes `summary.json` (repair) or `summary.<label>.json` (compare) with
     *  judge aggregates recomputed from the updated questions. Non-judge fields
     *  (markdown score, tool counts, answered/timeout counts) are copied from the
     *  existing canonical summary.
     *
     *  @param outPath        Summary file to write.
     *  @param canonicalPath  Canonical `summary.json` to inherit base fields from.
     *  @param answers        Updated question objects.
     *  @param judgeModel     Judge model used for this pass.
     *  @param label          Compare-mode label; `None` for repair mode.
     *  @param timestamp      Re-judge timestamp.
     */
    private def updateSummary(outPath: Path, canonicalPath: Path, answers: List[ujson.Value],
                              judgeModel: String, label: Option[String], timestamp: String): Unit =
    {
        val judged          = answers.filter(_("judgeStatus").str == "judged")
        val avgScore        = if (judged.isEmpty) 0.0 else judged.map(_("judgeScore").num).sum / judged.length
        val verdictStr      = (e: ujson.Value) => e.obj.get("verdict").flatMap { case Str(s) => Some(s); case _ => None }
        val citationJudged  = answers.filter(_.obj.get("citationVerdict").exists { case Str(_) => true; case _ => false })
        val avgCitationScore =
            if (citationJudged.isEmpty) 0.0 else citationJudged.map(_("citationScore").num).sum / citationJudged.length
        val citationVerdictStr = (e: ujson.Value) =>
            e.obj.get("citationVerdict").flatMap { case Str(s) => Some(s); case _ => None }
        val citationEligible = answers.count(_.obj.get("referenceCitations").exists(_.arr.nonEmpty))

        val base = if (Files.exists(canonicalPath)) Obj.from(ujson.read(Files.readString(canonicalPath)).obj)
                   else Obj()
        base("averageJudgeScore") = Num(avgScore)
        base("judgedCount")       = Num(judged.length)
        base("verdicts")          = Obj(
            "correct" -> Num(judged.count(verdictStr(_).contains("correct"))),
            "partial" -> Num(judged.count(verdictStr(_).contains("partial"))),
            "wrong"   -> Num(judged.count(verdictStr(_).contains("wrong")))
        )
        base("averageCitationScore") = if (citationJudged.isEmpty) Null else Num(avgCitationScore)
        base("citationJudgedCount")  = Num(citationJudged.length)
        base("citationEligibleCount") = Num(citationEligible)
        base("citationVerdicts")     = Obj(
            "correct" -> Num(citationJudged.count(citationVerdictStr(_).contains("correct"))),
            "partial" -> Num(citationJudged.count(citationVerdictStr(_).contains("partial"))),
            "wrong"   -> Num(citationJudged.count(citationVerdictStr(_).contains("wrong")))
        )
        base("judgeTimeoutCount") = Num(answers.count(_("judgeStatus").str == "judge-timeout"))
        base("judgeErrorCount")   = Num(answers.count(_("judgeStatus").str == "judge-error"))
        base("judgeRetryCount")   = Num(answers.count(_("judgeAttempts").num > 1))
        base("rejudged")          = Bool(true)
        base("rejudgeModel")      = Str(judgeModel)
        base("rejudgedAt")        = Str(timestamp)
        label.foreach(l => base("judgeLabel") = Str(l))
        Files.writeString(outPath, base.render(indent = 2))
    }

    /** Pretty-prints `dir` relative to whichever run root contains it. */
    private def runDirRelative(runDir: Path, dir: Path): String =
    {
        val normalizedRun  = runDir.toAbsolutePath.normalize()
        val artifactRoot   = artifactRunDir(normalizedRun)
        val normalizedDir  = dir.toAbsolutePath.normalize()
        val base =
            if (normalizedDir.startsWith(artifactRoot)) artifactRoot
            else if (normalizedDir.startsWith(normalizedRun)) normalizedRun
            else null
        if (base == null) normalizedDir.toString
        else base.relativize(normalizedDir).toString match
        {
            case "" => normalizedDir.getFileName.toString
            case r  => r
        }
    }
}

/**
 *  Maven entry point for [[EvalRescorer]]. Driven by the `RESCORE_ARGS`
 *  environment variable so the arguments reach the forked test JVM.
 *
 *  Usage:
 *    RESCORE_ARGS="latest" mvn test -Dsuites=agentica.eval.EvalRescorerSuite
 *    RESCORE_ARGS="latest --dry-run" mvn test -Dsuites=agentica.eval.EvalRescorerSuite
 *    RESCORE_ARGS="latest --label=gptoss-v2 --judge-model=google/gemma-4-12b" \
 *        mvn test -Dsuites=agentica.eval.EvalRescorerSuite
 *
 *  See [[EvalRescorer]] for the full argument reference.
 */
class EvalRescorerSuite extends org.scalatest.funsuite.AnyFunSuite
{
    test("rescore persisted eval answers")
    {
        sys.env.get("RESCORE_ARGS").map(_.trim).filter(_.nonEmpty) match
        {
            case Some(line) =>
                assert(EvalRescorer.run(line.split("\\s+").toList) == 0)
            case None =>
                info("skipped — set RESCORE_ARGS=\"<runDir|latest> [--label=..] [--dry-run]\" to run")
        }
    }
}
