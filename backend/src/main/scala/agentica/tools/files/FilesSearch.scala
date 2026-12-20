package agentica.tools.files

import agentica.agent.AgentEvent
import agentica.doc.{DocumentProvenance, PageBoundary, PageVisionTranscriber}
import agentica.search.{IndexKind, IndexScope, WorkspaceIndexer}
import agentica.shell.{PathSandbox, Presentation, ScratchEntry, ScratchProvenance}
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ErrorCode, ExecutionContext, FilesError, ToolBody, ToolResult, ToolStatus, UntrustedContent}
import agentica.tools.Tool
import java.nio.file.{Files, NoSuchFileException, Path}
import scala.collection.immutable.ListMap
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal
import scala.util.matching.Regex

/**
 *  Validated input for [[FilesSearch]].
 *  @param query    Search text; quoted phrases are required contiguous matches in both arms.
 *  @param rawPath  Workspace subtree or file to scope the search.
 *  @param scope    `workspace` (default) or `stored` (this run's scratch content).
 *  @param ref      Stored entry to search, e.g. `$scratch/__result_1__`; implies `stored` scope.
 *  @param limit    Maximum hits rendered per page (safety cap; the body budget usually binds first).
 *  @param cursor   Paging offset into the fused result list.
 *  @param mode      `hybrid` (default), `exact` (grep arm only), or `ranked` (BM25 arm only).
 *  @param useRegex  Treat `query` as a raw regex for the exact arm.
 *  @param recursive Descend into subdirectories of `path` (default true).
 *  @param include   Glob pattern matched against file names (default: no filter).
 */
case class FilesSearchInput(
    query:     String,
    rawPath:   Option[String],
    scope:     String,
    ref:       Option[String],
    limit:     Int,
    cursor:    Int,
    mode:      String,
    useRegex:  Boolean,
    recursive: Boolean,
    include:   Option[String]
)

/**
 *  One rendered search hit.
 *  @param sourcePath  Workspace-relative path or `$scratch/<key>` for stored entries.
 *  @param startLine   First line of the matched range (1-based).
 *  @param endLine     Last line of the matched range (1-based).
 *  @param score       Fused RRF score; only comparable within one result set.
 *  @param snippet     Excerpt shown to the model.
 *  @param origin      Which arms contributed: `exact`, `ranked`, or `exact+ranked`.
 *  @param pageRange   Inclusive source-document page span when the hit has trustworthy
 *                     paginated provenance; `None` for non-paginated or scratch content.
 *  @param untrusted   Whether the hit came from web-derived content.
 */
case class SearchHitView(
    sourcePath: String,
    startLine:  Int,
    endLine:    Int,
    score:      Double,
    snippet:    String,
    origin:     String,
    pageRange:  Option[(Int, Int)] = None,
    untrusted:  Boolean = false
)

/**
 *  Raw output of [[FilesSearch.execute]].
 *  @param hits        Hits rendered for the requested page.
 *  @param total       Size of the fused result list (capped).
 *  @param totalCapped Whether the fused list hit the internal ceiling.
 *  @param cursor      Offset this page started at.
 *  @param scope       Scope that was searched.
 *  @param mode        Mode that was applied.
 *  @param indexNote   Refresh summary when the index pass was partial.
 *  @param moreCommand Exact next call for the following page, when one exists.
 *  @param error       `None` on success; `Some(e)` on failure.
 */
case class FilesSearchOutput(
    hits:        List[SearchHitView],
    total:       Int,
    totalCapped: Boolean,
    cursor:      Int,
    scope:       String,
    mode:        String,
    indexNote:   Option[String],
    moreCommand: Option[String],
    error:       Option[FilesError] = None
)

/**
 *  Implements `files_search` as hybrid lexical retrieval.
 *
 *  Two arms run over the selected corpus and are fused with reciprocal rank
 *  fusion: an exact arm (line grep with context and table expansion) and a
 *  BM25 arm over the FTS5 chunk index. `scope=workspace` refreshes the index
 *  incrementally before searching; `scope=stored` searches this run's
 *  scratchpad entries and their indexed rows. Results share one hit shape and
 *  page by character budget. When more hits remain, a one-line continuation
 *  note precedes the hits — qualified as lower-relevance for the ranked arms —
 *  and the body ends on the last hit, so the trailing content is evidence
 *  rather than an invitation to keep paging.
 */
object FilesSearch extends Tool[FilesSearchInput, FilesSearchOutput]
{
    /**
     *  Canonical tool name.
     */
    val name: String = "files_search"

    /** Cap on extra context lines added when expanding a match to its enclosing table. */
    private val MaxTableExpansionLines = 60

    /** Ceiling on the fused result list; displayed as `200+` when reached. */
    private val MaxFusedHits = 200

    /** Files examined by the exact arm per call. */
    private val MaxScanFiles = 2000

    /** Bytes examined by the exact arm per call. */
    private val MaxScanBytes = 50L * 1024 * 1024

    /** Reciprocal rank fusion constant. */
    private val RrfK = 60

    /** Maximum snippet lines kept per hit. */
    private val SnippetMaxLines = 12

    /**
     *  Maximum characters kept from one snippet line. At [[SnippetMaxLines]] lines
     *  per hit this keeps even a pathological single-line or wide-table hit far
     *  below the body budget, so one hit cannot make the whole page a scratch
     *  reference. The window is centered on query evidence rather than blindly
     *  taking the line prefix.
     */
    private val MaxHitLineChars = 500

    /**
     *  Largest span a merged hit may cover. A hit's line range is the model's
     *  read target, so it must stay tight enough for `files_read lines=a-b` to
     *  land on the evidence; wider merges chain unrelated matches into blobs
     *  that point nowhere.
     */
    private val MaxMergedSpanLines = 30

    /**
     *  Argument schema for help generation and system-prompt tool index.
     */
    val schema: CommandSchema = CommandSchema(
        fullName = name,
        summary  = "Hybrid search (exact + ranked) over workspace files or stored content",
        args     = List(
            ArgSpec("query",  "Search terms; quote a phrase to require it, commas separate alternatives", required = true),
            ArgSpec("path",   "Workspace path scope (subtree or file)",                        required = false),
            ArgSpec("scope",  "workspace (default) or stored (this run's scratch content)",    required = false),
            ArgSpec("ref",    "Stored entry to search, e.g. $scratch/__result_1__; implies scope=stored", required = false),
            ArgSpec("limit",  "Maximum hits per page (default 8)",                             required = false),
            ArgSpec("cursor", "Paging offset into the result list (default 0)",                required = false),
            ArgSpec("mode",      "hybrid (default), exact, or ranked",                         required = false),
            ArgSpec("regex",     "Treat query as a raw regex for the exact arm",               required = false),
            ArgSpec("recursive", "Descend into subdirectories (default: true)",                required = false),
            ArgSpec("include",   "Glob pattern matched against file names (default: none)",    required = false)
        ),
        example  = """files_search query="revenue growth" path=reports/"""
    )

    /**
     *  Validates search arguments and the scope/ref/path matrix.
     *  @param args  Raw key-value argument map from the tokenizer.
     *  @return      Validated input or an [[ArgError]].
     */
    def validate(args: Map[String, String]): Either[ArgError, FilesSearchInput] =
    {
        val query = args.get("query").map(_.trim).filter(_.nonEmpty)
        if (query.isEmpty) return Left(ArgError("Missing required argument: query", Some("query")))
        val useRegex = args.getOrElse("regex", "false").toLowerCase == "true"
        if (!useRegex)
        {
            val plan = buildQueryPlan(query.get)
            if (plan.quotedRaw.isEmpty && plan.bareTerms.isEmpty)
            {
                return Left(ArgError(
                    "Query has no searchable terms after punctuation splitting (e.g. query=|); use words or regex=true for a raw pattern",
                    Some("query"),
                    hints = List("Use words or quoted phrases; for literal table rows read the file region instead.")))
            }
            if (!plan.orMode && plan.quotedRaw.nonEmpty && (plan.quotedRaw.size > 1 || plan.bareTerms.nonEmpty))
            {
                return Left(ArgError(
                    "Quoted phrases mixed with other terms are ambiguous without commas",
                    Some("query"),
                    hints = List("Separate alternatives with commas, e.g. query=\"Exhibit 4\", \"revenue growth\"; a single quoted phrase needs no comma.")))
            }
        }

        val ref    = args.get("ref").map(_.trim).filter(_.nonEmpty)
        val path   = args.get("path").map(_.trim).filter(_.nonEmpty)
        val scope  = args.get("scope").map(_.trim.toLowerCase)
            .getOrElse(if (ref.isDefined) "stored" else "workspace")
        val mode   = args.get("mode").map(_.trim.toLowerCase).getOrElse("hybrid")
        val limit  = args.get("limit").flatMap(_.toIntOption).getOrElse(8).max(1).min(50)
        val cursor = args.get("cursor").flatMap(_.toIntOption).getOrElse(0).max(0)

        if (!Set("workspace", "stored").contains(scope))
        {
            Left(ArgError(s"Invalid scope '$scope'; use workspace or stored", Some("scope")))
        }
        else if (!Set("hybrid", "exact", "ranked").contains(mode))
        {
            Left(ArgError(s"Invalid mode '$mode'; use hybrid, exact, or ranked", Some("mode")))
        }
        else if (scope == "workspace" && ref.isDefined)
        {
            Left(ArgError("ref implies scope=stored; omit scope or set scope=stored",
                Some("ref"), hints = List("Use scope=stored with ref=, or drop ref= for a workspace search.")))
        }
        else if (scope == "workspace" && path.exists(_.startsWith("$scratch")))
        {
            Left(ArgError("path must be a workspace path; use scope=stored or ref= for scratch content",
                Some("path"), hints = List("Example: files_search query=\"...\" scope=stored")))
        }
        else if (scope == "stored" && path.isDefined)
        {
            Left(ArgError("path is not valid with scope=stored; use ref= to target a stored entry",
                Some("path")))
        }
        else
        {
            Right(FilesSearchInput(
                query    = query.get,
                rawPath  = path,
                scope    = scope,
                ref      = ref,
                limit    = limit,
                cursor   = cursor,
                mode      = mode,
                useRegex  = args.getOrElse("regex", "false").toLowerCase == "true",
                recursive = args.getOrElse("recursive", "true").toLowerCase != "false",
                include   = args.get("include").map(_.trim).filter(_.nonEmpty)
            ))
        }
    }

    /**
     *  Runs the selected arms over the selected corpus and fuses the results.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Raw search output ready for [[render]].
     */
    def execute(input: FilesSearchInput, ctx: ExecutionContext): FilesSearchOutput =
    {
        val output =
            try
            {
                if (input.scope == "stored") searchStored(input, ctx)
                else searchWorkspace(input, ctx)
            }
            catch
            {
                case _: NoSuchFileException =>
                    FilesSearchOutput(Nil, 0, false, input.cursor, input.scope, input.mode, None, None,
                        Some(FilesError.NotFound))
                case ex: Exception =>
                    FilesSearchOutput(Nil, 0, false, input.cursor, input.scope, input.mode, None, None,
                        Some(FilesError.IoError(ex.getMessage)))
            }
        // Observability seam for eval/diagnostic joins: the harness records the
        // model-visible output per call; this event carries the execution-level
        // facts (arm counts, index state) keyed by the same traceId.
        agentica.observability.TraceLogger.info(ctx.traceId, "search_executed", Map(
            "query"      -> input.query,
            "scope"      -> input.scope,
            "mode"       -> input.mode,
            "cursor"     -> input.cursor.toString,
            "displayed"  -> output.hits.size.toString,
            "total"      -> output.total.toString,
            "capped"     -> output.totalCapped.toString,
            "indexNote"  -> output.indexNote.getOrElse(""),
            "error"      -> output.error.map(_.toErrorCode.value).getOrElse("")
        ))
        output
    }

    /**
     *  Formats the result page for LLM consumption, routing oversized pages to
     *  the scratchpad.
     *  @param output  Raw output from [[execute]].
     *  @param ctx     Runtime execution context for scratchpad storage.
     *  @return        Typed [[ToolResult]] ready for [[agentica.shell.Presentation]].
     */
    def render(output: FilesSearchOutput, ctx: ExecutionContext): ToolResult =
    {
        output.error match
        {
            case Some(FilesError.PathEscaped) =>
                ToolResult(status = ToolStatus.Err(
                    code    = FilesError.PathEscaped.toErrorCode,
                    message = "Path escapes workspace",
                    hints   = List("Use a path within the workspace root.")
                ))
            case Some(FilesError.NotFound) =>
                ToolResult(status = ToolStatus.Err(
                    code    = FilesError.NotFound.toErrorCode,
                    message = "Search path not found",
                    hints   = List("Check the path is correct and within the workspace.")
                ))
            case Some(FilesError.IoError(msg)) =>
                ToolResult(status = ToolStatus.Err(code = ErrorCode.InternalError, message = msg))
            case Some(error) =>
                ToolResult(status = ToolStatus.Err(code = error.toErrorCode, message = s"File search failed: ${error.toErrorCode.value}"))
            case None =>
                val untrusted = output.hits.exists(_.untrusted)
                val bodyText  = buildBody(output)
                val metadata = ListMap(
                    "Displaying" -> s"${output.hits.size} of ${output.total}${if (output.totalCapped) "+" else ""}",
                    "cursor"     -> output.cursor.toString,
                    "scope"      -> output.scope,
                    "mode"       -> output.mode
                ) ++ output.indexNote.map("index" -> _) ++
                    Option.when(untrusted)(UntrustedContent.MetadataKey -> "true")

                if (bodyText.length <= Presentation.BODY_BUDGET_CHARS)
                {
                    ToolResult(
                        status   = ToolStatus.Ok,
                        metadata = metadata,
                        body     = Some(ToolBody.Inline(bodyText))
                    )
                }
                else
                {
                    val key   = ctx.data.scratchpad.nextComputedKey()
                    val now   = System.currentTimeMillis()
                    val entry = ScratchEntry(
                        content      = bodyText,
                        sizeBytes    = bodyText.length.toLong,
                        lineCount    = bodyText.count(_ == '\n') + 1,
                        sourcePath   = key,
                        lastModified = now,
                        storedAt     = now,
                        provenance   = if (untrusted) ScratchProvenance.UntrustedWeb else ScratchProvenance.Trusted
                    )
                    val ref = ctx.data.scratchpad.store(key, entry)
                    ToolResult(
                        status   = ToolStatus.Ok,
                        metadata = metadata + ("stored" -> ref),
                        body     = Some(ToolBody.ScratchRef(
                            ref        = ref,
                            sourcePath = key,
                            sizeBytes  = bodyText.length.toLong,
                            lineCount  = bodyText.count(_ == '\n') + 1
                        ))
                    )
                }
        }
    }

    // ── Workspace scope ──────────────────────────────────────────────────────

    /**
     *  Refreshes and searches the workspace corpus.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Paged search output.
     */
    private def searchWorkspace(input: FilesSearchInput, ctx: ExecutionContext): FilesSearchOutput =
    {
        val rootStr = ctx.session.rootPath.getOrElse("")
        PathSandbox.resolve(rootStr, input.rawPath.getOrElse(".")) match
        {
            case Left(_) =>
                FilesSearchOutput(Nil, 0, false, input.cursor, input.scope, input.mode, None, None,
                    Some(FilesError.PathEscaped))
            case Right(rawStart) =>
                val startPath = redirectedMarkdown(rawStart)
                // PathSandbox returns canonical real paths; use the same canonical
                // root here so symlinked workspace roots relativize correctly.
                val rootAbs   = agentica.shell.PathSandbox.canonicalRoot(rootStr)
                // A file-targeted search only needs that file refreshed. Widening
                // the refresh scope to its parent makes a root-level file index
                // the entire workspace before returning a one-file result.
                val scopeAbs  = startPath
                val rootId    = rootAbs.toString
                val scope     = IndexScope(IndexKind.Workspace, rootId, None, None)

                // Result scope pushed into the ranked query: exact match covers a
                // file path, prefix match covers a directory subtree. `None` when
                // the search spans the whole workspace root.
                val startRel     = rootAbs.relativize(startPath).toString.replace('\\', '/')
                val pathConstraint =
                    if (startRel.isEmpty || startRel == ".") None else Some(startRel)

                // Incremental refresh before searching; progress is advisory.
                // mode=exact is the grep-only escape hatch and pays no indexing cost.
                val refreshStats = if (ctx.data.searchIndex.isAvailable && input.mode != "exact")
                    Some(new WorkspaceIndexer(ctx.data.searchIndex).refresh(rootAbs, Some(scopeAbs),
                        onProgress = (done, total) =>
                            ctx.onEvent(AgentEvent.ToolProgress(name,
                                s"Indexing: $done / ${math.max(total, 1)} files", done, math.max(total, 1)))))
                else None
                val indexNote = refreshStats.filter(_.partial).map(s =>
                    s"partial · indexed: ${s.indexed} · pending: ${s.pending}")

                val exactHits =
                    if (input.mode == "ranked") Nil
                    else exactArm(input, rootAbs, startPath, None)
                // Source lines for re-anchoring ranked chunks, cached per file:
                // the exact arm already pays the same read cost for text files.
                val lineCache = scala.collection.mutable.Map.empty[String, Option[IndexedSeq[String]]]
                def workspaceLines(srcPath: String): Option[IndexedSeq[String]] =
                    lineCache.getOrElseUpdate(srcPath,
                        try
                        {
                            val p = rootAbs.resolve(srcPath)
                            if (Files.isRegularFile(p)) Some(Files.readAllLines(p).asScala.toIndexedSeq)
                            else None
                        }
                        catch { case _: Exception => None })
                // The include glob is pushed into the ranked query as a
                // loose-but-safe file-name constraint, so excluded rows cannot
                // consume the FTS hit budget ahead of in-filter rows. Exact
                // glob semantics are still enforced by passesFilters below.
                val nameLike   = input.include.flatMap(includeNameLike)
                // Push non-recursive depth into SQLite. `sourcePath` is always
                // workspace-relative with forward slashes: direct children of
                // the root have depth zero, direct children of `sub/` depth one.
                val maxDepth =
                    if (input.recursive) None
                    else if (startRel.isEmpty || startRel == ".") Some(0)
                    else Some(startRel.count(_ == '/') + 1)
                val rankedHits = anchorRankedHits(input,
                    rankedArm(input, ctx, scope, None, pathConstraint, nameLike, maxDepth), workspaceLines)

                // Depth and filename filters are applied to each arm *before*
                // fusion, so out-of-filter hits cannot consume the fused hit
                // ceiling ahead of in-filter hits. Filtering depends only on
                // the source path, which fusion preserves, so pre-fusion
                // filtering is equivalent to post-fusion filtering except for
                // what the cap sees.
                val exactFiltered  = exactHits.filter(h => passesFilters(h, rootAbs, scopeAbs, input))
                val rankedFiltered = rankedHits.filter(h => passesFilters(h, rootAbs, scopeAbs, input))
                val fused          = fuse(exactFiltered, rankedFiltered)
                buildOutput(input, attributeWorkspaceHits(fused, rootAbs, workspaceLines), indexNote, ctx)
                    .copy(mode = effectiveMode(input, ctx))
        }
    }

    /**
     *  Redirects a raw document path to its converted Markdown sibling when the
     *  sibling exists, is at least as new as the document, and is itself
     *  searchable — the same rule the indexer applies for superseding. A stale
     *  `.md` left behind by an older conversion must not shadow the document,
     *  nor may an oversized, malformed, or separator-only failure artifact: it is never indexed and the
     *  exact arm skips it, so redirecting would hide the document's own
     *  indexed text layer.
     *  @param path  Resolved start path.
     *  @return      The `.md` sibling when present, fresh, and searchable; otherwise the original path.
     */
    private def redirectedMarkdown(path: Path): Path =
    {
        val lower = path.getFileName.toString.toLowerCase
        val isDoc = Files.isRegularFile(path) &&
            (lower.endsWith(".pdf") || lower.endsWith(".docx") || lower.endsWith(".pptx"))
        if (!isDoc) return path
        val name = path.getFileName.toString
        val md   = name.substring(0, name.lastIndexOf('.')) + ".md"
        val mdPath = path.getParent.resolve(md)
        val usable = try
            Files.isRegularFile(mdPath) &&
                DocumentProvenance.isUsableConversionFor(mdPath, path)
        catch
        {
            case NonFatal(_) => false
        }
        if (usable) mdPath else path
    }

    // ── Stored scope ─────────────────────────────────────────────────────────

    /**
     *  Searches scratch content: the exact arm covers entries currently in the
     *  pad, the ranked arm covers persisted rows — including file-backed rows
     *  from earlier runs whose pad entries are gone.
     *
     *  The two corpora differ deliberately: pad contents are per-run and exact,
     *  indexed rows are session-durable but only searchable through BM25. A
     *  `ref=` drill-down into a missing pad entry re-hydrates file-backed refs
     *  from disk so the exact arm still applies; computed keys have no backing
     *  file and rely on the ranked arm.
     *
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Paged search output.
     */
    private def searchStored(input: FilesSearchInput, ctx: ExecutionContext): FilesSearchOutput =
    {
        val entries: List[(String, ScratchEntry)] =
            input.ref match
            {
                case Some(r) =>
                    ctx.data.scratchpad.get(r).orElse(
                        agentica.shell.ScratchHydration.hydrate(r, ctx.data.scratchpad,
                            ctx.session.rootPath.getOrElse(""))
                    ).map(e => r.stripPrefix("$scratch/") -> e).toList
                case None    => ctx.data.scratchpad.entriesSnapshot
            }

        val pattern    = buildPattern(input)
        val phraseRes  = phrasePatternsOf(input)
        val exactHits  = if (input.mode == "ranked") Nil
                         else entries.flatMap { case (key, e) => exactHitsInText(key, e.content, pattern, phraseRes) }
                              .sortBy(h => !h.phraseHit)
        val rankedHits = if (input.mode == "exact") Nil
                         else
                             try storedRanked(input, ctx)
                             catch
                             {
                                 case ex: Exception =>
                                     agentica.observability.TraceLogger.warn(ctx.traceId,
                                         "stored_ranked_failed", Map("error" -> String.valueOf(ex.getMessage)))
                                     Nil
                             }
        buildOutput(input, fuse(exactHits, rankedHits), None, ctx)
            .copy(mode = effectiveMode(input, ctx))
    }

    /**
     *  Ranked arm over stored rows: the session's file-backed rows plus the
     *  current run's computed rows, optionally narrowed to one entry.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Raw ranked hits with `$scratch/` display paths.
     */
    private def storedRanked(input: FilesSearchInput, ctx: ExecutionContext): List[RawHit] =
    {
        if (!ctx.data.searchIndex.isAvailable) return Nil

        val scopes = input.ref match
        {
            case Some(r) => List(IndexScope(IndexKind.Stored, "", Some(ctx.session.id), runFor(r.stripPrefix("$scratch/"), ctx)))
            case None    => List(
                IndexScope(IndexKind.Stored, "", Some(ctx.session.id), None),
                IndexScope(IndexKind.Stored, "", Some(ctx.session.id), Some(ctx.traceId)))
        }

        // A drill-down constraint goes into the query itself so chunks from
        // other entries cannot crowd out the drilled entry under the hit ceiling.
        val drillKey = input.ref.map(_.stripPrefix("$scratch/"))
        val chunkHits = runFTSPasses(input, ctx.traceId, expr =>
            scopes.flatMap(s => ctx.data.searchIndex.search(s, expr, MaxFusedHits, drillKey)))
            .filter(h => input.ref.forall(r => r == s"$$scratch/${h.sourcePath}"))
            .distinctBy(h => (h.sourcePath, h.chunkIndex))
            .map(h => RawHit(
                sourcePath = s"$$scratch/${h.sourcePath}",
                startLine  = h.startLine,
                endLine    = h.endLine,
                snippet    = h.snippet,
                exact      = false,
                ranked     = true
            ))
        // Re-anchor chunks against the scratchpad text (keys carry the $scratch/ prefix here).
        anchorRankedHits(input, chunkHits, srcPath =>
            ctx.data.scratchpad.get(srcPath.stripPrefix("$scratch/")).map(_.content.split("\n", -1).toIndexedSeq))
    }

    // ── Arms ─────────────────────────────────────────────────────────────────

    /**
     *  Exact (grep) arm: line matches with context, table expansion, and range
     *  merging. Searches text files on disk; raw office documents are served by
     *  the ranked arm.
     *  @param input     Validated input.
     *  @param rootAbs   Absolute workspace root.
     *  @param startPath File or directory to scan.
     *  @param displayPrefix Optional display prefix (unused for workspace).
     *  @return          Raw exact hits with score 1.0 semantics.
     */
    private def exactArm(input: FilesSearchInput, rootAbs: Path, startPath: Path,
                         displayPrefix: Option[String]): List[RawHit] =
    {
        val pattern  = buildPattern(input)
        val phraseRes = phrasePatternsOf(input)
        val out      = ListBuffer.empty[RawHit]
        var files   = 0
        var bytes   = 0L
        val maxDepth = if (input.recursive) Int.MaxValue else 1
        // The include glob is applied while scanning, not after fusion: hits
        // from excluded files must never consume the scan budget or the fused
        // hit ceiling ahead of hits from matching files.
        val includeMatcher = input.include.map(g =>
            java.nio.file.FileSystems.getDefault.getPathMatcher(s"glob:$g"))
        val stream   = Files.walk(startPath, maxDepth)
        try
        {
            val it = stream.iterator().asScala
            while (it.hasNext && files < MaxScanFiles && bytes < MaxScanBytes && out.size < MaxFusedHits)
            {
                val file = it.next()
                if (isScannable(rootAbs, file) &&
                    includeMatcher.forall(_.matches(file.getFileName)))
                {
                    val size = try Files.size(file) catch { case NonFatal(_) => 0L }
                    files += 1
                    bytes += size
                    val rel = rootAbs.relativize(file).toString.replace('\\', '/')
                    val display = displayPrefix.map(p => s"$p$rel").getOrElse(rel)
                    val lines =
                        try Files.readAllLines(file).asScala.toIndexedSeq
                        catch { case _: Exception => IndexedSeq.empty }
                    out ++= hitsInLines(display, lines, pattern, phraseRes)
                }
            }
        }
        finally
        {
            stream.close()
        }
        // Phrase hits lead the arm: a contiguous `Exhibit 4` match must outrank
        // the scattered loose-term matches that share the query. The sort is
        // stable, so file order is preserved within each group.
        out.toList.sortBy(h => !h.phraseHit)
    }

    /**
     *  Exact hits within one stored entry's text.
     *  @param key           Scratch key of the entry.
     *  @param text          Entry content.
     *  @param pattern       Compiled match pattern.
     *  @param phrasePatterns Contiguous-phrase patterns used to annotate phrase hits.
     *  @return              Raw exact hits with `$scratch/` display paths.
     */
    private def exactHitsInText(key: String, text: String, pattern: Regex,
                                phrasePatterns: List[Regex]): List[RawHit] =
    {
        val lines = text.split("\n", -1).toIndexedSeq
        hitsInLines(s"$$scratch/$key", lines, pattern, phrasePatterns)
    }

    /**
     *  Expands one matching line index to its display range: ±2 lines of
     *  context, extended to cover the enclosing table when the match sits in
     *  one (capped by [[MaxTableExpansionLines]]).
     *  @param lines  Source lines.
     *  @param idx    Zero-based index of the matching line.
     *  @return       Zero-based inclusive `(start, end)` line range.
     */
    private def expandAround(lines: IndexedSeq[String], idx: Int): (Int, Int) =
    {
        var start = math.max(0, idx - 2)
        var end   = math.min(lines.length - 1, idx + 2)
        if ((start to end).exists(i => lines(i).trim.startsWith("|")))
        {
            var extra = 0
            while (start > 0 && extra < MaxTableExpansionLines && lines(start - 1).trim.startsWith("|"))
            {
                start -= 1
                extra += 1
            }
            while (end < lines.length - 1 && extra < MaxTableExpansionLines && lines(end + 1).trim.startsWith("|"))
            {
                end += 1
                extra += 1
            }
        }
        start -> end
    }

    /**
     *  Converts ranked chunk hits into tight evidence-anchored hits.
     *
     *  FTS chunks span up to 60 lines and overlap by design, so a raw chunk hit
     *  is a coarse location and its 12-token FTS snippet need not show the best
     *  evidence. Re-anchoring scans the chunk's lines in the source text for the
     *  contiguous phrase first, then the line with the most distinct query
     *  tokens, and rebuilds the hit as a narrow ±2-line (table-expanded) range
     *  with a snippet taken from the anchor — the same shape the exact arm
     *  produces, so fusion merges only genuinely shared evidence.
     *
     *  @param input    Validated input (provides the query plan).
     *  @param hits     Ranked chunk hits in arm order.
     *  @param linesOf  Source lines for a hit's `sourcePath`, when available.
     *  @return         Anchored hits in the original order; unresolvable sources
     *                  keep their original chunk span.
     */
    private def anchorRankedHits(input: FilesSearchInput, hits: List[RawHit],
                                 linesOf: String => Option[IndexedSeq[String]]): List[RawHit] =
    {
        if (hits.isEmpty) return hits
        val plan        = buildQueryPlan(input.query)
        val phraseRes   = plan.phrasePatterns
        val tokenLows   = plan.ftsTokens.map(_.toLowerCase).filter(_.length > 1).distinct

        hits.map { h =>
            linesOf(h.sourcePath) match
            {
                case Some(lines) if lines.nonEmpty =>
                    val from = math.max(0, h.startLine - 1)
                    val to   = math.min(lines.length - 1, h.endLine - 1)
                    if (from > to) h
                    else
                    {
                        val indices = from to to
                        // A line-initial phrase is a caption or heading — the
                        // definitional evidence — while a mid-sentence phrase is
                        // usually a passing mention (`as depicted in Exhibit 4`).
                        // Caption anchors also sit directly above their tables, so
                        // table expansion exposes the rows a mention-only anchor
                        // would miss. Each phrase pattern is tried in query order.
                        def anchorOf(pp: Regex): Option[Int] =
                        {
                            val matches = indices.filter(i => pp.findFirstIn(lines(i)).isDefined)
                            matches.find { i =>
                                pp.findFirstMatchIn(lines(i)).exists { m =>
                                    val prefix = lines(i).take(m.start)
                                    prefix.forall(c => c.isWhitespace || "#>*-`".contains(c))
                                }
                            }.orElse(matches.headOption)
                        }
                        val anchor  =
                            phraseRes.view.map(anchorOf).find(_.isDefined).flatten.orElse {
                                    if (tokenLows.isEmpty) None
                                    else
                                    {
                                        val scored = indices.map { i =>
                                            val low = lines(i).toLowerCase
                                            i -> tokenLows.count(t => low.contains(t))
                                        }
                                        val best = scored.maxBy(_._2)
                                        if (best._2 > 0) Some(best._1) else None
                                    }
                                }
                        anchor match
                        {
                            case Some(idx) =>
                                val (s, e) = expandAround(lines, idx)
                                val isPhrase = phraseRes.exists(pp => pp.findFirstIn(lines(idx)).isDefined)
                                RawHit(
                                    sourcePath = h.sourcePath,
                                    startLine  = s + 1,
                                    endLine    = e + 1,
                                    snippet    = lines.slice(s, math.min(e + 1, s + SnippetMaxLines)).mkString("\n"),
                                    exact      = h.exact,
                                    ranked     = h.ranked,
                                    phraseHit  = isPhrase,
                                    evidenceRange = Some(idx + 1 -> (idx + 1))
                                )
                            case None => h
                        }
                    }
                case _ => h
            }
        }
    }

    /**
     *  Finds matches in a line buffer and returns merged, context-expanded ranges.
     *  @param display       Display path for the source.
     *  @param lines         Source lines.
     *  @param pattern       Compiled match pattern.
     *  @param phrasePatterns Contiguous-phrase patterns; hits whose range contains
     *                        a phrase match are flagged `phraseHit`.
     *  @return              One hit per merged range.
     */
    private def hitsInLines(display: String, lines: IndexedSeq[String], pattern: Regex,
                            phrasePatterns: List[Regex] = Nil): List[RawHit] =
    {
        if (lines.isEmpty) return Nil
        val matchIdx = lines.indices.filter(i => pattern.findFirstIn(lines(i)).isDefined)
        if (matchIdx.isEmpty) return Nil

        val ranges = ListBuffer.empty[(Int, Int, Int, Int)]
        for (idx <- matchIdx)
        {
            val (s, e) = expandAround(lines, idx)
            ranges += ((s, e, idx, idx))
        }

        val merged = ListBuffer.empty[(Int, Int, Int, Int)]
        ranges.sortBy(_._1).foreach { case (s, e, matchStart, matchEnd) =>
            // Merge overlapping ranges only while the combined span stays a
            // credible read target; beyond the cap the matches are distinct
            // evidence and must remain separately navigable hits.
            if (merged.nonEmpty && s <= merged.last._2 + 1 && math.max(merged.last._2, e) - merged.last._1 < MaxMergedSpanLines)
            {
                val last = merged.last
                merged.update(merged.length - 1,
                    (last._1, math.max(last._2, e), math.min(last._3, matchStart), math.max(last._4, matchEnd)))
            }
            else merged += ((s, e, matchStart, matchEnd))
        }

        merged.toList.map { case (s, e, matchStart, matchEnd) =>
            val snippet = lines.slice(s, math.min(e + 1, s + SnippetMaxLines)).mkString("\n")
            val phrase  = phrasePatterns.exists(pp =>
                (s to e).exists(i => pp.findFirstIn(lines(i)).isDefined))
            RawHit(
                sourcePath = display,
                startLine  = s + 1,
                endLine    = e + 1,
                snippet    = snippet,
                exact      = true,
                ranked     = false,
                phraseHit  = phrase,
                evidenceRange = Some((matchStart + 1) -> (matchEnd + 1))
            )
        }
    }

    /**
     *  Ranked arm: BM25 over the chunk index, with AND-first and OR fallback.
     *
     *  Failures degrade to no ranked hits rather than failing the whole search:
     *  the exact arm's results must survive a malformed-expression or index
     *  error in this arm.
     *
     *  @param input         Validated input.
     *  @param ctx           Runtime execution context.
     *  @param scope         Index scope to search.
     *  @param prefix        Optional display prefix for hits.
     *  @param pathConstraint Optional workspace-relative path constraint pushed into the query.
     *  @param nameLike      Optional file-name `LIKE` constraint pushed into the query.
     *  @param maxDepth      Optional source-path depth constraint pushed into the query.
     *  @return              Raw ranked hits.
     */
    private def rankedArm(input: FilesSearchInput, ctx: ExecutionContext, scope: IndexScope,
                          prefix: Option[String], pathConstraint: Option[String] = None,
                          nameLike: Option[String] = None,
                          maxDepth: Option[Int] = None): List[RawHit] =
    {
        if (!ctx.data.searchIndex.isAvailable || input.mode == "exact") return Nil

        val hits =
            try runFTSPasses(input, ctx.traceId, expr => ctx.data.searchIndex.search(scope, expr, MaxFusedHits, pathConstraint, nameLike, maxDepth))
            catch
            {
                case ex: Exception =>
                    agentica.observability.TraceLogger.warn(ctx.traceId, "ranked_arm_failed",
                        Map("error" -> String.valueOf(ex.getMessage)))
                    Nil
            }

        hits.map(h => RawHit(
            sourcePath = prefix.map(p => s"$p${h.sourcePath}").getOrElse(h.sourcePath),
            startLine  = h.startLine,
            endLine    = h.endLine,
            snippet    = h.snippet,
            exact      = false,
            ranked     = true
        ))
    }

    // ── Fusion, paging, rendering ────────────────────────────────────────────

    /**
     *  One candidate hit before fusion.
     *  @param sourcePath Display path.
     *  @param startLine  First line of the range.
     *  @param endLine    Last line of the range.
     *  @param snippet    Excerpt.
     *  @param exact      Whether the exact arm produced it.
     *  @param ranked     Whether the ranked arm produced it.
     *  @param evidenceRange  Inclusive lines containing the matching evidence,
     *                        when narrower than the context-expanded display range.
     *  @param pageRange  Inclusive source-document page attribution.
     */
    private case class RawHit(sourcePath: String, startLine: Int, endLine: Int,
                              snippet: String, exact: Boolean, ranked: Boolean,
                              phraseHit: Boolean = false,
                              evidenceRange: Option[(Int, Int)] = None,
                              pageRange: Option[(Int, Int)] = None)

    /**
     *  Fuses the two arms with reciprocal rank fusion and merges overlapping
     *  ranges within the same source.
     *  @param exactHits   Exact-arm hits in arm order.
     *  @param rankedHits  Ranked-arm hits in arm order.
     *  @return            Fused `(hit, score)` pairs best first capped at [[MaxFusedHits]], and whether the cap was exceeded.
     */
    private def fuse(exactHits: List[RawHit], rankedHits: List[RawHit]): (List[(RawHit, Double)], Boolean) =
    {
        val exactRank  = exactHits.zipWithIndex.map { case (h, i) => h -> i }.toMap
        val rankedRank = rankedHits.zipWithIndex.map { case (h, i) => h -> i }.toMap

        /**
         *  Best reciprocal-rank contribution of one arm's constituents.
         *  Summing every constituent inflated merged blobs by hit count rather
         *  than evidence quality; the best constituent per arm is the RRF-correct
         *  measure, and corroboration across arms still scores higher because
         *  the two arm maxima add.
         *
         *  @param group  Constituent raw hits of one merged group.
         *  @param arm    `true` for the exact arm, `false` for ranked.
         *  @return       Strongest single contribution of that arm, or 0.
         */
        def bestContribution(group: ListBuffer[RawHit], arm: Boolean): Double =
        {
            val constituents = if (arm) group.filter(_.exact) else group.filter(_.ranked)
            constituents.flatMap(h =>
                (if (arm) exactRank.get(h) else rankedRank.get(h)).map(i => 1.0 / (RrfK + i + 1))
            ).fold(0.0)(math.max)
        }

        val fused = ListBuffer.empty[(RawHit, Double)]
        for ((source, hits) <- (exactHits ++ rankedHits).groupBy(_.sourcePath))
        {
            val groups = ListBuffer.empty[ListBuffer[RawHit]]
            for (h <- hits.sortBy(h => (h.startLine, h.endLine)))
            {
                groups.lastOption match
                {
                    // Merge only while the combined span stays a credible read
                    // target. Ranked hits are re-anchored to tight evidence ranges
                    // before fusion, so overlapping here means genuinely shared
                    // evidence — not adjacent chunks chaining through a document.
                    case Some(g) if h.startLine <= g.map(_.endLine).max + 2 &&
                        math.max(g.map(_.endLine).max, h.endLine) - g.map(_.startLine).min < MaxMergedSpanLines => g += h
                    case _ => groups += ListBuffer(h)
                }
            }
            for (g <- groups)
            {
                val snippet = g.find(_.exact).map(_.snippet).getOrElse(g.head.snippet)
                val evidenceRanges = g.flatMap(_.evidenceRange).toList
                val evidenceRange =
                    if (evidenceRanges.isEmpty) None
                    else Some(evidenceRanges.map(_._1).min -> evidenceRanges.map(_._2).max)
                val merged = RawHit(
                    sourcePath = source,
                    startLine  = g.map(_.startLine).min,
                    endLine    = g.map(_.endLine).max,
                    snippet    = snippet,
                    exact      = g.exists(_.exact),
                    ranked     = g.exists(_.ranked),
                    phraseHit  = g.exists(_.phraseHit),
                    evidenceRange = evidenceRange
                )
                fused += merged -> (bestContribution(g, arm = true) + bestContribution(g, arm = false))
            }
        }
        // Deterministic ordering: score first, then source and position so equal
        // scores render identically across runs and output hashes stay comparable.
        val ordered = fused.sortBy { case (h, score) => (-score, h.sourcePath, h.startLine, h.endLine) }.toList
        (ordered.take(MaxFusedHits), ordered.size > MaxFusedHits)
    }

    /**
     *  Adds canonical source-document names and page spans to fused workspace hits
     *  whose `.md` source has strict page provenance. Hits from raw office text
     *  layers, hand-written Markdown without a unique source sibling, legacy
     *  separator caches, malformed marker sequences, and scratch content are left
     *  unchanged rather than given fabricated attribution.
     *
     *  @param fused    Fused `(hit, score)` pairs and the hit-cap flag.
     *  @param rootAbs  Absolute workspace root.
     *  @param linesOf  Source-line lookup already used for ranked-hit anchoring.
     *  @return         Fused hits with canonical citation targets where provenance exists.
     */
    private def attributeWorkspaceHits(
        fused:   (List[(RawHit, Double)], Boolean),
        rootAbs: Path,
        linesOf: String => Option[IndexedSeq[String]]
    ): (List[(RawHit, Double)], Boolean) =
    {
        val (hits, capped) = fused
        val provenanceCache = scala.collection.mutable.Map.empty[String, Option[(String, Option[List[PageBoundary]])]]

        def provenance(sourcePath: String): Option[(String, Option[List[PageBoundary]])] =
            provenanceCache.getOrElseUpdate(sourcePath, {
                if (!sourcePath.toLowerCase.endsWith(".md")) None
                else
                {
                    val markdownPath = rootAbs.resolve(sourcePath).normalize()
                    if (!markdownPath.startsWith(rootAbs) || !Files.isRegularFile(markdownPath)) None
                    else
                    {
                        DocumentProvenance.uniqueSourceForMarkdown(markdownPath)
                            .filter(source => DocumentProvenance.isUsableConversionFor(markdownPath, source))
                            .map { source =>
                                val canonical = rootAbs.relativize(source.toAbsolutePath.normalize())
                                    .toString.replace('\\', '/')
                                val boundaries = linesOf(sourcePath).flatMap { lines =>
                                    PageVisionTranscriber.pageBoundaries(lines.mkString("\n"))
                                }
                                canonical -> boundaries
                            }
                    }
                }
            })

        def pagesFor(hit: RawHit, boundaries: List[PageBoundary]): Option[(Int, Int)] =
        {
            val (evidenceStart, evidenceEnd) = hit.evidenceRange.getOrElse(hit.startLine -> hit.endLine)
            for
            {
                first <- boundaries.find(b => evidenceStart >= b.startLine && evidenceStart <= b.endLine)
                last  <- boundaries.find(b => evidenceEnd >= b.startLine && evidenceEnd <= b.endLine)
            }
            yield (first.pageNumber, last.pageNumber)
        }

        val attributed = hits.map { case (hit, score) =>
            val enriched = provenance(hit.sourcePath).map { case (canonical, boundaries) =>
                val range = boundaries.flatMap(pagesFor(hit, _))
                hit.copy(sourcePath = canonical, pageRange = range)
            }
            enriched.getOrElse(hit) -> score
        }
        (attributed, capped)
    }

    /**
     *  Builds the paged output from a fused hit list.
     *  @param input      Validated input.
     *  @param fused      Fused `(hit, score)` pairs, best first.
     *  @param indexNote  Refresh summary when the index pass was partial.
     *  @return           Paged output including the continuation command.
     */
    private def buildOutput(input: FilesSearchInput, fused: (List[(RawHit, Double)], Boolean),
                            indexNote: Option[String], ctx: ExecutionContext): FilesSearchOutput =
    {
        val (hits, capped) = fused
        val total          = hits.size
        val page   = hits.drop(input.cursor)

        // Select hits contiguously until the body budget is exhausted; always
        // take at least one. Selection stops at the first hit that does not
        // fit the remaining budget rather than skipping ahead to a smaller
        // one: every hit is already bounded well below the full page budget,
        // so a hit that fails to fit here always fits as the first hit of a
        // fresh page. Skipping ahead would either duplicate the smaller hit
        // on the next page (cursor counted by hits shown) or drop the skipped
        // hit forever (cursor counted by positions examined). With contiguous
        // consumption neither happens, and the continuation cursor is exactly
        // the last consumed result index + 1.
        val budget   = Presentation.BODY_BUDGET_CHARS - 200
        val selected = ListBuffer.empty[(RawHit, Double)]
        var used     = 0
        var scanning = true
        val it       = page.iterator
        while (it.hasNext && selected.size < input.limit && scanning)
        {
            val (h, score) = it.next()
            val rendered = renderHit(input.cursor + selected.size + 1, hitView(input, h, score, ctx)).length
            if (selected.isEmpty || used + rendered <= budget)
            {
                selected += h -> score
                used += rendered
            }
            else scanning = false
        }

        val views = selected.map { case (h, score) => hitView(input, h, score, ctx) }.toList

        val consumedCount = views.size
        val more = if (input.cursor + consumedCount < total)
            Some(nextCommand(input, input.cursor + consumedCount))
        else None

        FilesSearchOutput(views, total, capped, input.cursor, input.scope, input.mode, indexNote, more)
    }

    /**
     *  Renders one hit block.
     *  @param rank 1-based display rank.
     *  @param view Hit to render.
     *  @return     Block text.
     */
    private def renderHit(rank: Int, view: SearchHitView): String =
    {
        val pages = view.pageRange.map { case (first, last) =>
            if (first == last) s"page $first" else s"pages $first-$last"
        }
        val location = pages.map(p => s"$p  lines ${view.startLine}-${view.endLine}")
            .getOrElse(s"lines ${view.startLine}-${view.endLine}")
        val header  = f"[$rank] ${view.sourcePath}  $location  score ${view.score}%.3f  (${view.origin})"
        val citeAs  = pages.map(p => s"\n    cite_as: (${view.sourcePath}, $p)").getOrElse("")
        val snippet = view.snippet.split("\n", -1).map(l => s"    $l").mkString("\n")
        s"$header$citeAs\n$snippet"
    }

    /**
     *  Converts a raw hit to a display view.
     *  @param input Validated input; supplies the evidence used to center long lines.
     *  @param h     Raw hit.
     *  @param score Fused score.
     *  @return      Display view.
     */
    private def hitView(input: FilesSearchInput, h: RawHit, score: Double,
                        ctx: ExecutionContext): SearchHitView =
    {
        val origin =
            if (h.exact && h.ranked) "exact+ranked"
            else if (h.exact) "exact"
            else "ranked"
        SearchHitView(h.sourcePath, h.startLine, h.endLine, score, boundSnippetLines(input, h.snippet), origin,
            h.pageRange, isUntrustedSource(h.sourcePath, ctx))
    }

    /**
     *  Determines whether a hit came from web-derived content.
     *  @param sourcePath  Workspace path or `$scratch/` ref.
     *  @param ctx         Runtime execution context.
     *  @return            `true` for untrusted scratch entries or marked remote Markdown.
     */
    private def isUntrustedSource(sourcePath: String, ctx: ExecutionContext): Boolean =
    {
        if (sourcePath.startsWith("$scratch/")) {
            ctx.data.scratchpad.get(sourcePath).exists(_.provenance == ScratchProvenance.UntrustedWeb)
        }
        else
        {
            PathSandbox.resolve(ctx.session.rootPath.getOrElse(""), sourcePath).toOption.exists { path =>
                DocumentProvenance.isUntrusted(path) || {
                    try
                    {
                        val reader = Files.newBufferedReader(path)
                        try Option(reader.readLine()).exists(UntrustedContent.isMarked)
                        finally reader.close()
                    }
                    catch case _: Exception => false
                }
            }
        }
    }

    /**
     *  Bounds every line of a hit snippet while preserving the query evidence.
     *
     *  Wide minified/JSONL lines otherwise make a single selected hit exceed the
     *  page budget; because selection always admits the first hit, the whole page
     *  then overflowed to the scratchpad and the model saw no evidence at all.
     *  For long lines the window is centered on the first regex/literal/token
     *  match when one can be located, falling back to the line middle.
     *
     *  @param input    Validated search input.
     *  @param snippet  Raw snippet assembled from source lines.
     *  @return         Snippet with each line bounded to [[MaxHitLineChars]].
     */
    private def boundSnippetLines(input: FilesSearchInput, snippet: String): String =
    {
        val plan     = buildQueryPlan(input.query)
        val matchRe  = scala.util.Try(buildPattern(input)).toOption
        val literals = (plan.quotedRaw ++ plan.bareTerms).map(_.toLowerCase).filter(_.length > 1)
        val tokens   = plan.ftsTokens.map(_.toLowerCase).filter(_.length > 1)

        snippet.split("\n", -1).map { line =>
            if (line.length <= MaxHitLineChars) line
            else
            {
                val lower = line.toLowerCase
                val literalIdx = literals.flatMap(t => Option.when(lower.contains(t))(lower.indexOf(t))).sorted.headOption
                val tokenIdx   = tokens.flatMap(t => Option.when(lower.contains(t))(lower.indexOf(t))).sorted.headOption
                val matchIdx   = matchRe.flatMap(_.findFirstMatchIn(line).map(_.start))
                val anchor     = matchIdx.orElse(literalIdx).orElse(tokenIdx).getOrElse(line.length / 2)
                val half       = MaxHitLineChars / 2
                val start      = math.max(0, anchor - half)
                val end        = math.min(line.length, start + MaxHitLineChars)
                val adjusted   = math.max(0, end - MaxHitLineChars)
                val prefix     = if (adjusted > 0) "…" else ""
                val suffix     = if (end < line.length) "…" else ""
                prefix + line.substring(adjusted, end) + suffix
            }
        }.mkString("\n")
    }

    /**
     *  Builds the exact continuation command for the next page.
     *  @param input   Validated input.
     *  @param cursor  Offset for the next page.
     *  @return        `files_search` command string.
     */
    private def nextCommand(input: FilesSearchInput, cursor: Int): String =
    {
        /**
         *  Quotes one argument value for the continuation command.
         *  @param v  Raw argument value.
         *  @return   Double-quoted value with embedded quotes escaped.
         */
        def quoted(v: String): String = "\"" + v.replace("\"", "\\\"") + "\""

        val parts   = ListBuffer(s"query=${quoted(input.query)}")
        input.rawPath.foreach(p => parts += s"path=${quoted(p)}")
        if (input.scope == "stored") parts += "scope=stored"
        input.ref.foreach(r => parts += s"ref=${quoted(r)}")
        if (input.mode != "hybrid") parts += s"mode=${input.mode}"
        if (input.limit != 8) parts += s"limit=${input.limit}"
        if (input.useRegex) parts += "regex=true"
        if (!input.recursive) parts += "recursive=false"
        input.include.foreach(g => parts += s"include=${quoted(g)}")
        parts += s"cursor=$cursor"
        s"$name ${parts.mkString(" ")}"
    }

    /**
     *  Renders the body text for one page. When more hits remain, a compact
     *  one-line continuation note precedes the hits — phrased as
     *  lower-relevance for the ranked arms, since hit quality decays down the
     *  ordering and the productive next step is usually reading around the
     *  best hit rather than paging. The body always ends on the last hit so
     *  the trailing content is evidence, not an invitation to page.
     *  @param output  Paged output.
     *  @return        Body text.
     */
    private def buildBody(output: FilesSearchOutput): String =
    {
        if (output.hits.isEmpty)
        {
            if (output.scope == "stored")
                return "No matches.\n\nhint: if the scratchpad is empty or the ref was evicted, " +
                    "read or search workspace files first to populate stored content."
            return "No matches."
        }
        val blocks = output.hits.zipWithIndex.map { case (v, i) => renderHit(output.cursor + i + 1, v) }
        val body   = blocks.mkString("\n")
        val rendered = output.moreCommand match
        {
            case None => body
            case Some(cmd) =>
                val remaining = output.total - output.cursor - output.hits.size
                val count     = if (output.totalCapped) s"$remaining+" else remaining.toString
                val header    =
                    if (output.mode == "exact")
                        s"$count more matches — for more entries, use: $cmd"
                    else
                        s"$count more lower-relevance matches — page further only if the hits below are insufficient: $cmd"
                s"$header\n\n$body"
        }
        if (output.hits.exists(_.untrusted)) UntrustedContent.mark(rendered, "files_search") else rendered
    }

    // ── Query preparation ────────────────────────────────────────────────────

    /**
     *  Structured interpretation of one query string.
     *
     *  @param phrase         Contiguous token sequence of the whole query, present
     *                        when the query is multiword after punctuation splitting
     *                        and the user did not list comma-separated alternatives.
     *                        Repeated words are preserved: `very very good` must not
     *                        collapse to `very good`.
     *  @param quotedRaw      Raw quoted contents in query order; quoting means the
     *                        complete contiguous phrase is required.
     *  @param quotedTokens   Token list per quoted phrase (parallel to `quotedRaw`);
     *                        empty when the quoted text has no alphanumeric tokens.
     *  @param bareTerms      Non-quoted literals (comma/whitespace/pipe separated).
     *  @param ftsTokens      All alphanumeric tokens in query order, deduplicated —
     *                        used for evidence scoring and the bare-query passes.
     *  @param phrasePatterns Token-boundary regexes with whitespace/hyphen-flexible
     *                        separators: the whole-query phrase plus every
     *                        token-bearing quoted phrase.
     *  @param orMode         True when commas mark explicit alternatives; the arms
     *                        then OR the units instead of phrase/AND passes.
     */
    private case class QueryPlan(
        phrase:         Option[String],
        quotedRaw:      List[String],
        quotedTokens:   List[List[String]],
        bareTerms:      List[String],
        ftsTokens:      List[String],
        phrasePatterns: List[Regex],
        orMode:         Boolean
    )

    /**
     *  Builds the query plan for one input.
     *
     *  Semantics: an unquoted multiword query is phrase-preferred — contiguous
     *  matches outrank loose ones but loose term matches remain for recall.
     *  A quoted phrase is *required*: it must match contiguously, and the search
     *  never falls back to its individual words. Commas mark alternatives, which
     *  may mix quoted phrases and bare terms (`"revenue growth", margins`).
     *  Punctuation splits into token boundaries (`sector-exposure` finds
     *  `sector exposure`; `14.10%` becomes the adjacent bigram `14 10` in FTS).
     *
     *  @param query  Raw query text.
     *  @return       The plan for both arms.
     */
    private def buildQueryPlan(query: String): QueryPlan =
    {
        val phraseR  = "\"([^\"]+)\"".r
        val quoted   = phraseR.findAllMatchIn(query).map(_.group(1).trim).filter(_.nonEmpty).toList
        val rest     = phraseR.replaceAllIn(query, " ")
        val hasComma = rest.contains(',')
        val rawTerms = rest.split("[,\\s|]+").map(_.trim).filter(_.nonEmpty).distinct.toList

        val quotedTokens = quoted.map(ftsTokensOf)
        val ftsTokens    = ftsTokensOf((quoted ++ rawTerms).mkString(" ")).distinct

        // The preferred whole-query phrase keeps the ordered tokens of the
        // original text WITH duplicates: `very very good` is a different phrase
        // from `very good`. `rest` is only well-defined without quotes, but the
        // guard already excludes quoted and comma queries.
        val wholeTokens =
            if (quoted.isEmpty && !hasComma) ftsTokensOf(rest) else Nil
        val wholePhrase =
            if (wholeTokens.size >= 2) Some(wholeTokens.mkString(" ")) else None

        val patterns = wholePhrase.map(_ => boundaryPhrasePattern(wholeTokens)).toList ++
            quotedTokens.filter(_.nonEmpty).map(boundaryPhrasePattern)

        QueryPlan(
            phrase         = wholePhrase,
            quotedRaw      = quoted,
            quotedTokens   = quotedTokens,
            bareTerms      = rawTerms,
            ftsTokens      = ftsTokens,
            phrasePatterns = patterns,
            orMode         = hasComma
        )
    }

    /**
     *  Splits text into alphanumeric FTS tokens.
     *  @param text  Raw text.
     *  @return      Tokens containing at least one letter or digit, in order.
     */
    private def ftsTokensOf(text: String): List[String] =
        text.split("[^\\p{L}\\p{N}_]+").map(_.trim)
            .filter(t => t.nonEmpty && t.exists(c => c.isLetterOrDigit)).toList

    /**
     *  Compiles a token-boundary regex for one contiguous token sequence with
     *  whitespace/hyphen-flexible separators. The lookarounds stop `Exhibit 4`
     *  from matching `Exhibit 40` or a phrase inside a longer alphanumeric run;
     *  FTS needs no such guard because its phrases match whole tokens.
     *  @param tokens  Ordered phrase tokens.
     *  @return        Case-insensitive phrase regex.
     */
    private def boundaryPhrasePattern(tokens: List[String]): Regex =
        s"(?i)(?<![\\p{L}\\p{N}_])${tokens.map(Regex.quote).mkString("[\\s\\-]+")}(?![\\p{L}\\p{N}_])".r

    /**
     *  Compiles the exact-arm pattern from the query.
     *  Token-bearing quoted phrases contribute their boundary phrase patterns:
     *  a required phrase never degrades to its individual words. Bare terms are
     *  loose recall — whole-token beneath a preferred whole-query phrase, and
     *  grep-like substrings otherwise so numbers and IDs still match literally.
     *  Quoted text without alphanumeric tokens (e.g. punctuation) falls back to
     *  a literal substring, which FTS cannot express but grep can.
     *  @param input  Validated input.
     *  @return       Case-insensitive regex matching any phrase or term unit.
     */
    private def buildPattern(input: FilesSearchInput): Regex =
    {
        if (input.useRegex) return s"(?i)${input.query}".r
        val plan = buildQueryPlan(input.query)

        val tokenlessQuoted = plan.quotedRaw.zip(plan.quotedTokens).collect {
            case (raw, tokens) if tokens.isEmpty => Regex.quote(raw)
        }
        val barePieces =
            if (plan.phrase.isDefined)
                plan.bareTerms.map(l =>
                    s"(?<![\\p{L}\\p{N}_])${Regex.quote(l)}(?![\\p{L}\\p{N}_])")
            else plan.bareTerms.map(Regex.quote)
        val pieces = plan.phrasePatterns.map(_.pattern.pattern) ++ barePieces ++ tokenlessQuoted
        if (pieces.isEmpty) "(?!)".r
        else s"(?i)${pieces.mkString("(", "|", ")")}".r
    }

    /**
     *  Compiles the contiguous-phrase regexes used to prioritise exact hits:
     *  the preferred whole-query phrase plus every required quoted phrase.
     *  @param input  Validated input.
     *  @return       Phrase patterns, empty when the query has no phrase units.
     */
    private def phrasePatternsOf(input: FilesSearchInput): List[Regex] =
        if (input.useRegex) Nil else buildQueryPlan(input.query).phrasePatterns

    /**
     *  Builds one FTS5 boolean expression over the query tokens.
     *
     *  Every term is emitted as a quoted phrase — `"term"` or `"term"*` for
     *  prefix matching — so user input can never produce FTS5 operators:
     *  uppercase `AND`/`OR`/`NOT` in the query become literal tokens rather
     *  than syntax. Terms are pre-stripped to letters, digits, and underscore,
     *  so no embedded-quote escape is possible.
     *
     *  @param tokens  Alphanumeric tokens in query order.
     *  @param op      `AND` for the precise pass, `OR` for the relaxed fallback.
     *  @return        Sanitised match expression; empty when nothing usable remains.
     */
    private def ftsBoolExpr(tokens: List[String], op: String): String =
    {
        tokens.map(ftsTermExpr).filter(_.nonEmpty).distinct match
        {
            case Nil     => ""
            case List(p) => p
            case ps      => ps.mkString(s" $op ")
        }
    }

    /**
     *  Emits one loose term as a quoted FTS5 token — `"term"`, or `"term"*`
     *  for prefix matching on terms of four characters or more. The token is
     *  pre-stripped to letters, digits, and underscore so no embedded-quote
     *  escape is possible. Quoted user phrases do not use this helper: they
     *  must match exactly, so prefix widening would undo the quoting contract.
     *  @param token  Raw token.
     *  @return       Sanitised FTS5 term expression; empty when nothing usable remains.
     */
    private def ftsTermExpr(token: String): String =
    {
        val cleaned = token.replaceAll("[^\\p{L}\\p{N}_]", "")
        if (cleaned.isEmpty) ""
        else if (cleaned.length >= 4) s""""$cleaned"*"""
        else s""""$cleaned""""
    }

    /**
     *  The ordered FTS5 passes for one query: contiguous phrase first (highest
     *  precision), then the AND pass, with the OR fallback only when both are
     *  empty. Comma-separated queries skip straight to OR — the user listed
     *  explicit alternatives. Single-token queries collapse to one pass.
     *  @param input  Validated input.
     *  @return       `(precise, fallback)` — labeled precise passes in priority order
     *                (`phrase`/`and`), and the labeled OR fallback used only when all
     *                precise passes are empty.
     */
    private def ftsPasses(input: FilesSearchInput): (List[(String, String)], Option[(String, String)]) =
    {
        val plan = buildQueryPlan(input.query)
        if (plan.ftsTokens.isEmpty) return (Nil, None)

        /**
         *  Emits one contiguous FTS5 phrase for a quoted token sequence. The
         *  tokens are pre-stripped alphanumeric, so no escaping is needed, and
         *  there is deliberately no prefix widening: a quoted phrase is an
         *  exactness contract.
         *  @param tokens  Ordered phrase tokens.
         *  @return        Quoted FTS5 phrase; empty when the sequence is empty.
         */
        def phraseExprOf(tokens: List[String]): String =
            if (tokens.isEmpty) "" else "\"" + tokens.mkString(" ") + "\""

        if (plan.orMode)
        {
            // Alternatives: quoted phrases stay contiguous FTS5 phrases; bare
            // terms stay loose prefix tokens. Tokens inside a required phrase
            // must never leak into the loose pool, or a chunk matching one bare
            // word of the phrase would surface as evidence for the whole phrase.
            val units = plan.quotedTokens.filter(_.nonEmpty).map(phraseExprOf) ++
                plan.bareTerms.flatMap(ftsTokensOf).map(ftsTermExpr)
            val orExpr = units.filter(_.nonEmpty).distinct match
            {
                case Nil     => ""
                case List(u) => u
                case us      => us.mkString(" OR ")
            }
            return (List("or" -> orExpr).filter(_._2.nonEmpty), None)
        }

        if (plan.quotedTokens.nonEmpty)
        {
            // A lone required phrase: the contiguous FTS5 phrase is the only
            // pass. Validation rejects quote/term mixes without commas, so this
            // is a single phrase; no fallback may undo the quoting contract.
            val passes = plan.quotedTokens.filter(_.nonEmpty).map(phraseExprOf)
                .map("phrase" -> _).filter(_._2.nonEmpty).distinctBy(_._2)
            return (passes, None)
        }

        val orExpr     = ftsBoolExpr(plan.ftsTokens, "OR")
        val phraseExpr = plan.phrase.map(p => "phrase" -> ("\"" + p + "\""))
        val andExpr    = "and" -> ftsBoolExpr(plan.ftsTokens, "AND")
        val precise    = (phraseExpr.toList ++ List(andExpr)).filter(_._2.nonEmpty).distinctBy(_._2)
        val fallback   =
            if (orExpr.nonEmpty && !precise.exists(_._2 == orExpr)) Some("or" -> orExpr)
            else None
        (precise, fallback)
    }

    /**
     *  Runs the FTS passes in priority order: every precise pass contributes,
     *  deduplicated by chunk, and the OR fallback fires only when all precise
     *  passes come back empty — never merely because they produced fewer hits
     *  than a page, which previously diluted precise answers with weak matches.
     *  Emits a `search_ranked_passes` observability event with per-pass hit
     *  counts and whether the fallback ran, so eval traces can explain why the
     *  ranked arm returned what it did.
     *  @param input    Validated input.
     *  @param traceId  Trace identifier for the observability event.
     *  @param search   One scoped FTS query: expression to hits.
     *  @return         Hits best-pass first, BM25 order within a pass.
     */
    private def runFTSPasses(input: FilesSearchInput, traceId: String, search: String => List[agentica.search.SearchHit]): List[agentica.search.SearchHit] =
    {
        val (precise, fallback) = ftsPasses(input)
        if (precise.isEmpty && fallback.isEmpty) return Nil
        val perPass      = precise.map { case (label, expr) => label -> search(expr) }
        val preciseHits  = perPass.flatMap(_._2).distinctBy(h => (h.sourcePath, h.chunkIndex))
        val fallbackHits =
            if (preciseHits.nonEmpty) Nil
            else fallback.toList.flatMap { case (_, expr) => search(expr) }
                .distinctBy(h => (h.sourcePath, h.chunkIndex))
        // perPass fields come last so they win key collisions: in comma-alternative
        // mode the single pass is itself labeled "or", and its hit count must not
        // be overwritten by the zero-sized fallback count (no fallback exists in
        // that mode). In phrase/AND mode no pass is labeled "or", so the fallback
        // count survives as before.
        val fields = Map("fallbackRan" -> (preciseHits.isEmpty && fallbackHits.nonEmpty).toString,
            "orHits"      -> fallbackHits.size.toString,
            "query"       -> input.query) ++
            perPass.map { case (label, hits) => s"${label}Hits" -> hits.size.toString }.toMap
        agentica.observability.TraceLogger.info(traceId, "search_ranked_passes", fields)
        if (preciseHits.nonEmpty) preciseHits else fallbackHits
    }


    /**
     *  Translates an `include` glob into a SQL `LIKE` pattern over the bare
     *  file name, for pushing into the ranked query. Only simple globs — `*`
     *  and `?` wildcards with no character classes, brace groups, escapes, or
     *  path separators — are translatable; anything richer yields `None` and
     *  the ranked arm runs unconstrained (the in-memory filter still enforces
     *  exact semantics). The translation is loose-but-safe: SQL `%`/`_` match
     *  a superset of what the glob matches, so no in-filter row is ever
     *  excluded. Literal `%`, `_`, and the `#` escape character are escaped.
     *
     *  @param glob  User-supplied include glob, matched against file names.
     *  @return      SQL `LIKE` pattern with `#` as escape character, when translatable.
     */
    private def includeNameLike(glob: String): Option[String] =
    {
        if (glob.exists(c => c == '[' || c == ']' || c == '{' || c == '}' || c == '\\' || c == '/')) None
        else
        {
            val sb = new StringBuilder
            for (c <- glob)
            {
                c match
                {
                    case '*'               => sb.append('%')
                    case '?'               => sb.append('_')
                    case '#' | '%' | '_'   => sb.append('#').append(c)
                    case other             => sb.append(other)
                }
            }
            Some(sb.toString)
        }
    }

    /**
     *  The mode the search effectively ran in, for honest metadata. When the
     *  ranked index is unavailable, a `hybrid` or `ranked` request degrades to
     *  grep-only behaviour and reports `exact` rather than the requested mode.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       `exact` when degraded, otherwise the requested mode.
     */
    private def effectiveMode(input: FilesSearchInput, ctx: ExecutionContext): String =
        if (input.mode != "exact" && !ctx.data.searchIndex.isAvailable) "exact" else input.mode

    /**
     *  Applies the depth and filename filters to one hit.
     *
     *  Applied to each arm's hits before fusion so both arms are filtered
     *  identically and out-of-filter hits never consume the fused hit ceiling:
     *  `recursive=false` drops hits in subdirectories of the search scope, and
     *  `include` keeps only hits whose file name matches the glob.
     *
     *  @param h        Hit to test.
     *  @param rootAbs  Absolute workspace root.
     *  @param scopeAbs Absolute search scope (directory or file).
     *  @param input    Validated input carrying the filters.
     *  @return         `true` when the hit should be kept.
     */
    private def passesFilters(h: RawHit, rootAbs: Path, scopeAbs: Path, input: FilesSearchInput): Boolean =
    {
        if (h.sourcePath.startsWith("$scratch/")) return true
        val scopeRel = rootAbs.relativize(scopeAbs).toString.replace('\\', '/')
        val underScope =
            if (scopeRel.isEmpty || scopeRel == ".") h.sourcePath
            else if (h.sourcePath == scopeRel) Path.of(scopeRel).getFileName.toString
            else if (h.sourcePath.startsWith(scopeRel + "/")) h.sourcePath.drop(scopeRel.length + 1)
            else return false

        if (!input.recursive && underScope.contains("/")) return false
        input.include match
        {
            case Some(glob) =>
                java.nio.file.FileSystems.getDefault
                    .getPathMatcher(s"glob:$glob")
                    .matches(Path.of(underScope).getFileName)
            case None => true
        }
    }

    /**
     *  Whether a walked path should be scanned by the exact arm.
     *
     *  Textual eligibility is content-based, matching the indexer: known
     *  extensions are a fast path, unknown and extensionless files pass when
     *  they sniff as non-binary, so `.rs`, `Makefile` and scripts are greppable.
     *  Office documents are excluded — their binary containers are meaningless
     *  to line grep; the ranked arm serves them from the extracted text layer.
     *
     *  Hidden and skipped-directory segments are tested on the **root-relative**
     *  path: checking absolute-path segments both misses hidden directories
     *  inside the workspace (`.aws/credentials` has a visible leaf) and
     *  wrongly excludes every file when the workspace itself sits under a
     *  parent named `build`/`target`/`venv` or similar.
     *
     *  @param rootAbs  Absolute workspace root.
     *  @param path     Walked path.
     *  @return         `true` for regular, non-symlinked text files.
     */
    private def isScannable(rootAbs: Path, path: Path): Boolean =
    {
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) return false
        if (Files.size(path) > agentica.search.TextExtractor.MaxFileBytes) return false
        val rel = rootAbs.relativize(path)
        if (agentica.search.TextExtractor.hasHiddenSegment(rel)) return false
        if (rel.iterator().asScala.exists(seg => agentica.search.TextExtractor.isSkippedDir(seg.toString))) return false
        agentica.search.TextExtractor.mayContainText(path) && !agentica.search.TextExtractor.isDocument(path)
    }

    /**
     *  Run qualifier for a scratch key: computed keys are run-scoped.
     *  @param key  Scratch key.
     *  @param ctx  Runtime execution context carrying the run trace id.
     *  @return     The run id for `__result_N__` keys, otherwise `None`.
     */
    private def runFor(key: String, ctx: ExecutionContext): Option[String] =
    {
        if (key.startsWith("__result_")) Some(ctx.traceId) else None
    }
}
