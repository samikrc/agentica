//> using scala 3.7.4
//> using dep com.lihaoyi::upickle:4.4.3

/** Read-only analysis of persisted eval tool traces for the AG-65 stopping question:
 *  does the agent keep searching after the evidence is already sufficient, and do those
 *  rounds add anything?
 *
 *  Usage (from the project root; no arguments needed):
 *    scala backend/src/test/scala/agentica/eval/retrieval-analysis.sc
 *
 *  Or from `backend/`:
 *    scala src/test/scala/agentica/eval/retrieval-analysis.sc
 *
 *  For every `tool-trace.jsonl` under the eval state and logs trees, the `files_search`
 *  calls of each question are replayed in order and scored:
 *
 *    - novelty — hit ranges `(path, startLine, endLine)` not returned by any earlier
 *      round of the same question; a zero-novelty round added no new evidence;
 *    - duplicate — the identical rendered search input (query + cursor + scope) already
 *      issued for the same question;
 *    - futile tail — rounds after the last round that produced novel evidence.
 *
 *  Results are split by judge verdict: the value case is only "correct answers with
 *  futile tails" — rounds saveable without losing accuracy. Futile tails on wrong or
 *  partial answers are a cost saving at best.
 *
 *  The pre-registered decision rule (AG-65): if futile-tail rounds are rare or
 *  concentrated on failing answers, no learned stopper is warranted and the
 *  deterministic duplicate-query fix is the better investment.
 *
 *  Output: `<agentica-data>/retrieval-analysis/<run-ts>/report.md` and `results.json`.
 *  Nothing is written into the repository.
 */

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** Home directory of the current user. */
val Home = sys.props("user.home")

/** Agentica data directory, mirroring `AppDirs.dataDir`. */
val DataDir: Path =
    sys.env.get("AGENTICA_DATA_DIR").map(Paths.get(_)).getOrElse {
        val os = sys.props("os.name").toLowerCase
        if os.contains("win") then Paths.get(sys.env.getOrElse("APPDATA", Home), "Agentica")
        else if os.contains("mac") then Paths.get(Home, "Library", "Application Support", "Agentica")
        else Paths.get(Home, ".local", "share", "Agentica")
    }.toAbsolutePath.normalize()

/** Agentica state directory, mirroring `AppDirs.stateDir`. */
val StateDir: Path =
    sys.env.get("AGENTICA_STATE_DIR").map(Paths.get(_)).getOrElse {
        val os = sys.props("os.name").toLowerCase
        if os.contains("win") then Paths.get(sys.env.getOrElse("APPDATA", Home), "Agentica", "state")
        else if os.contains("mac") then Paths.get(Home, "Library", "Application Support", "Agentica", "state")
        else Paths.get(Home, ".local", "state", "Agentica")
    }.toAbsolutePath.normalize()

/** Eval state tree containing run workspaces and (for older runs) artifacts. */
val EvalsRoot: Path = StateDir.resolve("evals")

/** Parallel per-run artifact tree under the data directory. */
val LogsRoot: Path = DataDir.resolve("logs")

/** Output root for analysis runs. */
val OutRoot: Path = DataDir.resolve("retrieval-analysis")

/** One replayed search round. */
case class Round(novelRanges: Int, totalRanges: Int, duplicate: Boolean, durationMs: Long, outputChars: Int)

/** All rounds of one judged question. */
case class QuestionTrace(
    run:      String,
    doc:      String,
    provider: String,
    session:  String,
    question: String,
    verdict:  String,
    rounds:   List[Round]
)
{

    /** Index of the last round that produced novel evidence; -1 when none did. */
    def lastNovel: Int = rounds.lastIndexWhere(_.novelRanges > 0)

    /** Rounds after the last novel round. */
    def tail: Int = if rounds.isEmpty then 0 else rounds.size - 1 - lastNovel

    /** Rounds that returned no new evidence at all. */
    def zeroNovelty: Int = rounds.count(_.novelRanges == 0)

    /** Rounds repeating an identical earlier search input. */
    def duplicates: Int = rounds.count(_.duplicate)
}

/** Parsed fields of one `files_search` trace record. */
case class SearchRecord(input: String, ranges: Set[(String, Int, Int)], durationMs: Long, outputChars: Int)

/** Locates every non-smoke `tool-trace.jsonl` in the eval state and logs trees.
 *
 *  @return Trace paths.
 */
def scanTraces(): List[Path] =
{
    val roots = List(EvalsRoot, LogsRoot)
    roots.flatMap { root =>
        if !Files.isDirectory(root) then Nil
        else
        {
            val stream = Files.walk(root)
            try
            {
                val buf = mutable.ArrayBuffer[Path]()
                stream.forEach { p =>
                    if p.getFileName.toString == "tool-trace.jsonl" && !p.toString.contains("/smoke/") then buf += p
                }
                buf.toList
            }
            finally stream.close()
        }
    }.distinct.sortBy(_.toString)
}

/** Splits a trace path into its run/document/provider/session components.
 *
 *  @param tracePath Trace path under either eval tree.
 *  @return Components below the tree root, deepest last.
 */
def relativeParts(tracePath: Path): List[String] =
{
    val roots = List(EvalsRoot, LogsRoot)
    roots.collectFirst {
        case root if tracePath.startsWith(root) =>
            root.relativize(tracePath.getParent).iterator().asScala.map(_.toString).toList
    }.getOrElse(Nil)
}

/** Resolves the `questions.json` for a trace, checking the same directory first and then
 *  the parallel tree with the same relative path.
 *
 *  @param tracePath Trace path.
 *  @return The questions file when found.
 */
def resolveQuestions(tracePath: Path): Option[Path] =
{
    val sibling = tracePath.getParent.resolve("questions.json")
    if Files.isRegularFile(sibling) then Some(sibling)
    else
    {
        val rel = relativeParts(tracePath)
        val candidates = List(
            EvalsRoot.resolve(rel.mkString("/")).resolve("questions.json"),
            LogsRoot.resolve(rel.mkString("/")).resolve("questions.json")
        )
        candidates.find(Files.isRegularFile(_))
    }
}

/** Normalises a rendered search input so pagination and scope differences stay distinct
 *  while whitespace differences do not.
 *
 *  @param input Raw rendered input.
 *  @return Lower-cased, whitespace-collapsed input.
 */
def normaliseInput(input: String): String =
    input.toLowerCase.replaceAll("\\s+", " ").trim

/** Extracts the fields the analysis needs from one trace record.
 *
 *  @param record Parsed trace line.
 *  @return Search record with hit ranges and timing.
 */
def searchRecord(record: ujson.Value): SearchRecord =
{
    val input = record.obj.get("input").map(_.str).getOrElse("")
    val hits  = record.obj.get("hits").filter(_ != ujson.Null).map(_.arr.toList).getOrElse(Nil)
    val ranges = hits.flatMap { h =>
        for
        {
            path  <- h.obj.get("path").map(_.str)
            start <- h.obj.get("startLine").map(_.num.toInt)
            end   <- h.obj.get("endLine").map(_.num.toInt)
        }
        yield (path, start, end)
    }.toSet
    SearchRecord(
        input       = normaliseInput(input),
        ranges      = ranges,
        durationMs  = record.obj.get("durationMs").map(_.num.toLong).getOrElse(0L),
        outputChars = record.obj.get("outputChars").map(_.num.toInt).getOrElse(0)
    )
}

/** Replays the search rounds of one question, computing novelty and duplicates.
 *
 *  @param searches Search records in call order.
 *  @return One round per search.
 */
def analyseRounds(searches: List[SearchRecord]): List[Round] =
{
    val seenRanges = mutable.HashSet[(String, Int, Int)]()
    val seenInputs = mutable.HashSet[String]()
    searches.map { s =>
        val novel = s.ranges.diff(seenRanges.toSet).size
        seenRanges ++= s.ranges
        val duplicate = seenInputs.contains(s.input)
        seenInputs += s.input
        Round(novel, s.ranges.size, duplicate, s.durationMs, s.outputChars)
    }
}

/** Reads one trace file and joins it with the sibling `questions.json`.
 *
 *  @param tracePath Path to `tool-trace.jsonl`.
 *  @return Judged questions that made at least one successful search.
 */
def readQuestionTrace(tracePath: Path): List[QuestionTrace] =
{
    resolveQuestions(tracePath) match
    {
        case None => Nil
        case Some(questionsPath) =>
            val questions = scala.util.Try(ujson.read(Files.readString(questionsPath)).arr.toList).getOrElse(Nil)
            val searchesByQuestion = mutable.LinkedHashMap[Int, mutable.ArrayBuffer[ujson.Value]]()
            Files.readAllLines(tracePath, StandardCharsets.UTF_8).forEach { line =>
                if line.trim.nonEmpty then
                {
                    try
                    {
                        val record = ujson.read(line)
                        val isSearch = record.obj.get("tool").exists(_.str == "files_search")
                        val ok       = record.obj.get("status").exists(_.str == "success")
                        if isSearch && ok then
                        {
                            val qIdx = record.obj.get("questionIndex").map(_.num.toInt).getOrElse(-1)
                            searchesByQuestion.getOrElseUpdate(qIdx, mutable.ArrayBuffer[ujson.Value]()) += record
                        }
                    }
                    catch case _: Exception => ()
                }
            }

            val parts = relativeParts(tracePath)
            searchesByQuestion.toList.flatMap { case (qIdx, searches) =>
                val idx = qIdx - 1
                if idx < 0 || idx >= questions.size then None
                else
                {
                    val question = questions(idx)
                    val verdict  = question.obj.get("verdict").filter(_ != ujson.Null).map(_.str).getOrElse("")
                    val answered = question.obj.get("status").exists(_.str == "answered")
                    if !answered || !Set("correct", "partial", "wrong").contains(verdict) then None
                    else
                    {
                        Some(QuestionTrace(
                            run      = parts.headOption.getOrElse(""),
                            doc      = parts.lift(1).getOrElse(""),
                            provider = parts.lift(2).getOrElse(""),
                            session  = parts.lift(3).getOrElse(""),
                            question = question.obj.get("question").map(_.str).getOrElse(""),
                            verdict  = verdict,
                            rounds   = analyseRounds(searches.toList.map(searchRecord))
                        ))
                    }
                }
            }
    }
}

/** Percentage helper that tolerates an empty denominator.
 *
 *  @param n Numerator.
 *  @param d Denominator.
 *  @return Percentage in `[0, 100]`.
 */
def pct(n: Int, d: Int): Double = if d == 0 then 0.0 else 100.0 * n / d

/** Writes the human-readable report.
 *
 *  @param path      Output path.
 *  @param questions Analysed question traces.
 */
def writeReport(path: Path, questions: List[QuestionTrace]): Unit =
{
    val sb = new StringBuilder
    val totalRounds  = questions.map(_.rounds.size).sum
    val zeroNovel    = questions.map(_.zeroNovelty).sum
    val duplicates   = questions.map(_.duplicates).sum
    val tailRounds   = questions.map(_.tail).sum
    val withTail     = questions.count(_.tail > 0)
    val correctTail  = questions.filter(q => q.verdict == "correct" && q.tail > 0)
    val failingTail  = questions.filter(q => q.verdict != "correct" && q.tail > 0)
    val meanDuration = if totalRounds == 0 then 0.0 else questions.flatMap(_.rounds).map(_.durationMs).sum.toDouble / totalRounds
    val meanChars    = if totalRounds == 0 then 0.0 else questions.flatMap(_.rounds).map(_.outputChars).sum.toDouble / totalRounds

    sb.append("# Retrieval trace novelty analysis\n\n")
    sb.append(s"Questions with search rounds: ${questions.size}; search rounds: $totalRounds.\n\n")
    sb.append("## Totals\n\n")
    sb.append("| metric | value |\n|---|---|\n")
    sb.append(f"| zero-novelty rounds | $zeroNovel/$totalRounds (${pct(zeroNovel, totalRounds)}%.1f%%) |\n")
    sb.append(f"| duplicate-query rounds | $duplicates/$totalRounds (${pct(duplicates, totalRounds)}%.1f%%) |\n")
    sb.append(f"| rounds after last novel round (futile tail) | $tailRounds/$totalRounds (${pct(tailRounds, totalRounds)}%.1f%%) |\n")
    sb.append(f"| questions with a futile tail | $withTail/${questions.size} (${pct(withTail, questions.size)}%.1f%%) |\n")
    sb.append(f"| mean round duration | $meanDuration%.0f ms |\n")
    sb.append(f"| mean round output | $meanChars%.0f chars |\n\n")

    sb.append("## Verdict by tail length\n\n")
    sb.append("| tail | questions | correct | partial | wrong |\n|---|---|---|---|---|\n")
    for bucket <- List(0, 1, 2) do
    {
        val group = questions.filter(q => if bucket == 2 then q.tail >= 2 else q.tail == bucket)
        if group.nonEmpty then
            sb.append(f"| ${if bucket == 2 then "2+" else bucket.toString} | ${group.size} | ${group.count(_.verdict == "correct")} | ${group.count(_.verdict == "partial")} | ${group.count(_.verdict == "wrong")} |\n")
    }

    sb.append("\n## Value case\n\n")
    sb.append(s"- Correct answers with a futile tail: ${correctTail.size} (tail rounds: ${correctTail.map(_.tail).sum}) — potentially saveable without accuracy loss.\n")
    sb.append(s"- Failing answers with a futile tail: ${failingTail.size} (tail rounds: ${failingTail.map(_.tail).sum}) — cost saving only.\n")
    val saveable = correctTail.map(_.tail).sum
    sb.append(f"- Estimated saving if stopped at the last novel round on correct answers: $saveable rounds ≈ ${saveable * meanDuration}%.0f ms and ${saveable * meanChars}%.0f output chars.\n")

    sb.append("\n## Per provider\n\n| provider | questions | rounds | futile tail | correct-with-tail |\n|---|---|---|---|---|\n")
    for (provider, group) <- questions.groupBy(_.provider).toList.sortBy(_._1) do
        sb.append(s"| $provider | ${group.size} | ${group.map(_.rounds.size).sum} | ${group.map(_.tail).sum} | ${group.count(q => q.verdict == "correct" && q.tail > 0)} |\n")

    sb.append("\n## Questions with futile tails\n\n")
    for q <- (correctTail ++ failingTail).sortBy(-_.tail).take(25) do
        sb.append(f"- `${q.provider}` verdict=${q.verdict} rounds=${q.rounds.size} tail=${q.tail} — ${q.question.take(100)}\n")
    if correctTail.isEmpty && failingTail.isEmpty then sb.append("(none)\n")

    Files.writeString(path, sb.toString, StandardCharsets.UTF_8)
}

/** Writes machine-readable results.
 *
 *  @param path      Output path.
 *  @param questions Analysed question traces.
 */
def writeJson(path: Path, questions: List[QuestionTrace]): Unit =
{
    val json = ujson.Obj(
        "questions" -> ujson.Arr(questions.map { q =>
            ujson.Obj(
                "run"         -> q.run,
                "document"    -> q.doc,
                "provider"    -> q.provider,
                "session"     -> q.session,
                "question"    -> q.question,
                "verdict"     -> q.verdict,
                "rounds"      -> q.rounds.size,
                "zeroNovelty" -> q.zeroNovelty,
                "duplicates"  -> q.duplicates,
                "lastNovel"   -> q.lastNovel,
                "tail"        -> q.tail,
                "roundDetail" -> ujson.Arr(q.rounds.map { r =>
                    ujson.Obj(
                        "novelRanges" -> r.novelRanges,
                        "totalRanges" -> r.totalRanges,
                        "duplicate"   -> r.duplicate,
                        "durationMs"  -> ujson.Num(r.durationMs.toDouble),
                        "outputChars" -> r.outputChars
                    )
                }*)
            )
        }*)
    )
    Files.writeString(path, ujson.write(json, indent = 2), StandardCharsets.UTF_8)
}

// ---- run ----

val traces = scanTraces()
println(s"tool traces found: ${traces.size}")
val questions = traces.flatMap(readQuestionTrace)
println(s"judged questions with search rounds: ${questions.size}")

val runDir = OutRoot.resolve(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(Instant.now().atZone(ZoneId.systemDefault())))
Files.createDirectories(runDir)
writeReport(runDir.resolve("report.md"), questions)
writeJson(runDir.resolve("results.json"), questions)
println(s"report written to $runDir")
