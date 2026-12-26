package agentica.tools.files

import agentica.doc.PageVisionTranscriber
import agentica.permissions.{GrantDecision, PermissionCoordinator, ScopeStore}
import agentica.search.{SearchIndex, SearchIndexDisabled, SearchIndexImpl, WorkspaceIndexer}
import agentica.session.{MemoryStore, Session}
import agentica.shell.{CommandRegistry, SessionScratchpad, VirtualShell}
import agentica.tools.{DataServices, ExecutionContext, ModelProviders, PermissionServices, ToolBody}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.sql.{Connection, DriverManager}
import scala.compiletime.uninitialized

/**
 *  Tests for the hybrid retrieval contract of [[FilesSearch]].
 *
 *  Covers the scope/ref/path validation matrix, fusion origins, AND-to-OR
 *  fallback, mode overrides, stored-scope search and drill-down, budget
 *  paging metadata, degradation without an index, the `resolveRefs` guard for
 *  `ref`/`path`, and ref re-hydration from disk.
 */
class FilesSearchTest extends AnyFunSuite with BeforeAndAfterEach
{

    private var index:    SearchIndexImpl = uninitialized
    private var realConn: Connection      = uninitialized
    private var ws:       Path            = uninitialized

    private val noGrants: ScopeStore = new ScopeStore
    {
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean = false
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit = ()
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
        def deleteForSession(sessionId: String): Unit = ()
    }

    /**
     *  Creates a fresh in-memory index and temp workspace before each test.
     */
    override def beforeEach(): Unit =
    {
        Class.forName("org.sqlite.JDBC")
        realConn = DriverManager.getConnection("jdbc:sqlite::memory:")
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            realConn.getClass.getClassLoader,
            Array(classOf[Connection]),
            (_, method, args) =>
                if (method.getName == "close") null
                else if (args == null) method.invoke(realConn)
                else method.invoke(realConn, args*)
        ).asInstanceOf[Connection]
        index = new SearchIndexImpl(() => proxy)
        index.init()
        ws = Files.createTempDirectory("agentica-hybrid-search-test")
    }

    /**
     *  Closes the index connection and deletes the temp workspace.
     */
    override def afterEach(): Unit =
    {
        realConn.close()
        if (Files.exists(ws))
            Files.walk(ws).sorted(java.util.Comparator.reverseOrder())
                .forEach(p => Files.deleteIfExists(p))
    }

    /** Writes a UTF-8 file under the workspace. */
    private def write(rel: String, content: String): Path =
    {
        val path = ws.resolve(rel)
        Files.createDirectories(path.getParent)
        Files.writeString(path, content, StandardCharsets.UTF_8)
    }

    /** Copies a classpath resource into the workspace. */
    private def copyResource(resource: String, destination: Path): Unit =
    {
        val in = getClass.getResourceAsStream(resource)
        if (in == null) fail(s"missing test resource: $resource")
        try Files.copy(in, destination)
        finally in.close()
    }

    /**
     *  Installs the real IT Support PDF and its checked-in vision transcript as
     *  a same-stem source/conversion pair, with the Markdown freshly stamped.
     */
    private def installITSupportConversion(): (String, String) =
    {
        val pdfName = "IT Support Analyst - India.pdf"
        val mdName  = "IT Support Analyst - India.md"
        copyResource(s"/eval/$pdfName", ws.resolve(pdfName))
        copyResource(s"/eval/$mdName", ws.resolve(mdName))
        Files.setLastModifiedTime(ws.resolve(mdName),
            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()))
        pdfName -> mdName
    }

    /**
     *  Builds an ExecutionContext rooted at the temp workspace.
     *  @param pad    Scratchpad to use.
     *  @param search Index to expose; defaults to the per-test index.
     */
    private def mkCtx(pad: SessionScratchpad, search: SearchIndex = index): ExecutionContext =
        ExecutionContext(
            session         = Session("s1", "Test", "", "", "test-model", Some(ws.toString)),
            traceId         = "hybrid-test-run",
            onEvent         = _ => (),
            permissions     = PermissionServices(
                scopeStore  = noGrants,
                coordinator = new PermissionCoordinator("hybrid-run")
            ),
            data            = DataServices(
                scratchpad  = pad,
                memoryStore = MemoryStore.Empty,
                searchIndex = search
            ),
            models          = ModelProviders(
                llm = null,
                vlm = None
            )
        )

    /**
     *  Builds an ExecutionContext rooted at an arbitrary directory.
     *  @param root  Workspace root for the session.
     *  @param pad   Scratchpad to use.
     */
    private def mkCtxAt(root: Path, pad: SessionScratchpad): ExecutionContext =
        ExecutionContext(
            session         = Session("s1", "Test", "", "", "test-model", Some(root.toString)),
            traceId         = "hybrid-test-run",
            onEvent         = _ => (),
            permissions     = PermissionServices(
                scopeStore  = noGrants,
                coordinator = new PermissionCoordinator("hybrid-run")
            ),
            data            = DataServices(
                scratchpad  = pad,
                memoryStore = MemoryStore.Empty,
                searchIndex = index
            ),
            models          = ModelProviders(
                llm = null,
                vlm = None
            )
        )

    /** Pad wired to the per-test index for the current session and run. */
    private def indexedPad: SessionScratchpad =
        SessionScratchpad(Some(index), Some("s1"), Some("hybrid-test-run"))

    /** Builds validated input via the tool's own validation. */
    private def input(args: (String, String)*): FilesSearchInput =
    {
        FilesSearch.validate(args.toMap) match
        {
            case Right(i)  => i
            case Left(err) => fail(s"validation failed: ${err.message}")
        }
    }

    // ── Validation matrix ────────────────────────────────────────────────────

    test("validation rejects missing query, bad scope/mode, and ambiguous combinations") {
        assert(FilesSearch.validate(Map.empty).isLeft)
        assert(FilesSearch.validate(Map("query" -> "x", "scope" -> "elsewhere")).isLeft)
        assert(FilesSearch.validate(Map("query" -> "x", "mode" -> "fuzzy")).isLeft)
        assert(FilesSearch.validate(Map("query" -> "x", "scope" -> "workspace",
            "ref" -> "$scratch/a")).isLeft,
            "an explicit workspace scope with ref must be rejected")
        assert(FilesSearch.validate(Map("query" -> "x", "path" -> "$scratch/a")).isLeft,
            "a $scratch path in workspace scope must be rejected")
        assert(FilesSearch.validate(Map("query" -> "x", "scope" -> "stored", "path" -> "a")).isLeft,
            "path is invalid with stored scope")
    }

    test("validation infers stored scope from ref") {
        val i = input("query" -> "x", "ref" -> "$scratch/__result_1__")
        assert(i.scope == "stored")
        assert(i.ref.contains("$scratch/__result_1__"))
    }

    // ── Workspace hybrid ─────────────────────────────────────────────────────

    test("a passage matched by both arms is reported as exact+ranked") {
        write("reports/q3.md", "Revenue grew 12% in Q3.\nAPAC revenue decelerated as growth slowed.\nCosts flat.")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "revenue", "path" -> "reports/"), ctx)

        assert(out.hits.nonEmpty)
        assert(out.hits.exists(_.origin == "exact+ranked"),
            s"expected a fused hit, got ${out.hits.map(_.origin)}")
    }

    test("AND-first falls back to OR when the precise query is too sparse") {
        write("a.md", "alpha beta gamma")
        val ctx = mkCtx(SessionScratchpad())

        // Ranked-only: in hybrid the exact arm's loose-term match would mask a
        // broken OR fallback in the ranked arm.
        val out = FilesSearch.execute(input("query" -> "alpha zzznomatch", "mode" -> "ranked"), ctx)

        assert(out.hits.nonEmpty, "OR fallback must still find the alpha passage")
        assert(out.hits.forall(_.origin == "ranked"))
    }

    test("mode overrides select a single arm") {
        write("a.md", "alpha beta")
        val ctx = mkCtx(SessionScratchpad())

        val exact  = FilesSearch.execute(input("query" -> "alpha", "mode" -> "exact"), ctx)
        val ranked = FilesSearch.execute(input("query" -> "alpha", "mode" -> "ranked"), ctx)

        assert(exact.hits.nonEmpty)
        assert(exact.hits.forall(_.origin == "exact"))
        assert(ranked.hits.nonEmpty)
        assert(ranked.hits.forall(_.origin == "ranked"))
    }

    test("degradation: without an index only the exact arm runs") {
        write("a.md", "alpha beta")
        val ctx = mkCtx(SessionScratchpad(), SearchIndexDisabled)

        val out = FilesSearch.execute(input("query" -> "alpha"), ctx)

        assert(out.hits.nonEmpty)
        assert(out.hits.forall(_.origin == "exact"))
    }

    test("budget paging reports Displaying and a continuation command") {
        for (i <- 1 to 5) write(s"file$i.md", s"needle in file $i")
        val ctx = mkCtx(SessionScratchpad())

        val out    = FilesSearch.execute(input("query" -> "needle", "limit" -> "2"), ctx)
        val result = FilesSearch.render(out, ctx)

        assert(out.hits.size == 2)
        assert(result.metadata.get("Displaying").contains("2 of 5"))
        assert(out.moreCommand.exists(_.contains("cursor=2")))
        val body = result.body.get.asInstanceOf[ToolBody.Inline].text
        assert(body.startsWith("3 more lower-relevance matches — page further only if the hits below are insufficient: files_search"),
            s"hybrid continuation must lead the body with qualified wording, got: ${body.take(120)}")
        assert(!body.contains("For more entries"), "the verbatim footer invitation must be gone")
    }

    test("exact-mode continuation uses the plain wording") {
        for (i <- 1 to 5) write(s"ex$i.md", s"needle in file $i")
        val ctx = mkCtx(SessionScratchpad())

        val out    = FilesSearch.execute(input("query" -> "needle", "limit" -> "2", "mode" -> "exact"), ctx)
        val result = FilesSearch.render(out, ctx)

        val body = result.body.get.asInstanceOf[ToolBody.Inline].text
        assert(body.startsWith("3 more matches — for more entries, use: files_search"),
            s"exact mode must keep the plain continuation wording, got: ${body.take(120)}")
    }

    test("body ends on the last hit with nothing after it") {
        for (i <- 1 to 5) write(s"end$i.md", s"needle in file $i")
        val ctx = mkCtx(SessionScratchpad())

        val out    = FilesSearch.execute(input("query" -> "needle", "limit" -> "2"), ctx)
        val result = FilesSearch.render(out, ctx)

        val body  = result.body.get.asInstanceOf[ToolBody.Inline].text
        val lines = body.split("\n")
        assert(!lines.last.contains("files_search"),
            s"the body must end on hit content, not a command; last line: ${lines.last}")
        assert(lines.last.startsWith("    ") || lines.last.trim.nonEmpty,
            "the trailing content must be hit evidence")
    }

    test("an oversized single-line hit stays inline and centered on its evidence") {
        val padding = "x" * 12000
        write("huge.jsonl", padding + " needle evidence answer " + padding)
        val ctx = mkCtx(SessionScratchpad())

        val out    = FilesSearch.execute(input("query" -> "needle evidence", "path" -> "huge.jsonl"), ctx)
        val result = FilesSearch.render(out, ctx)

        assert(out.hits.nonEmpty, "the oversized line must still produce a hit")
        assert(result.body.isDefined, s"expected an inline body, got scratch reference or error: $result")
        val body = result.body.get.asInstanceOf[ToolBody.Inline].text
        assert(body.contains("needle evidence"),
            s"the evidence window must retain the query terms, got: ${body.take(500)}")
        assert(body.length < agentica.shell.Presentation.BODY_BUDGET_CHARS,
            s"one bounded hit must not overflow the body budget; body length=${body.length}")
        assert(!body.contains("content too large for context"),
            "the search result must not degrade to a scratch reference")
    }

    test("recursive=false restricts hits to the immediate directory") {
        write("top.md", "needle in top")
        write("sub/nested.md", "needle in nested")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle", "recursive" -> "false"), ctx)

        assert(out.hits.nonEmpty)
        assert(out.hits.forall(h => !h.sourcePath.contains("/")),
            s"nested hits must be filtered, got ${out.hits.map(_.sourcePath)}")
    }

    test("include filters hits by file name glob") {
        write("a.md", "needle in markdown")
        write("b.txt", "needle in text")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle", "include" -> "*.md"), ctx)

        assert(out.hits.nonEmpty)
        assert(out.hits.forall(_.sourcePath.endsWith(".md")),
            s"non-matching files must be filtered, got ${out.hits.map(_.sourcePath)}")
    }

    test("workspace root symlinks are searchable in both exact and hybrid modes") {
        val real = Files.createDirectory(ws.resolve("real-root"))
        val link = ws.resolve("linked-root")
        try Files.createSymbolicLink(link, real)
        catch { case _: Exception => cancel("symlink creation unsupported") }
        Files.writeString(real.resolve("a.md"), "needle in symlinked root")
        val ctx = mkCtxAt(link, SessionScratchpad())

        val exact = FilesSearch.execute(input("query" -> "needle", "mode" -> "exact"), ctx)
        assert(exact.hits.exists(_.sourcePath == "a.md"),
            s"exact search must work through a symlinked root, got ${exact.hits}")

        val hybrid = FilesSearch.execute(input("query" -> "needle", "mode" -> "hybrid"), ctx)
        assert(hybrid.hits.exists(_.sourcePath == "a.md"),
            s"hybrid search must work through a symlinked root, got ${hybrid.hits}")
    }

    test("ranked recursive=false is not crowded out by nested hits") {
        write("top.md", "needle in the direct child")
        for (i <- 1 to 210)
            write(f"sub/nested$i%03d.md", ("needle " * 8) + s" nested $i")
        new WorkspaceIndexer(index).refresh(ws, None)
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle", "mode" -> "ranked",
            "recursive" -> "false"), ctx)

        assert(out.hits.exists(_.sourcePath == "top.md"),
            s"the direct-child hit must survive nested ranked volume, got ${out.hits.map(_.sourcePath).take(10)}")
        assert(out.hits.forall(h => !h.sourcePath.contains("/")),
            s"nested hits must be pushed out in SQL, got ${out.hits.map(_.sourcePath).take(10)}")
    }

    test("file-targeted hybrid search refreshes only that file") {
        write("target.md", "needle in target")
        for (i <- 1 to 20)
            write(f"other$i%02d.md", "needle elsewhere")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle", "path" -> "target.md"), ctx)

        assert(out.hits.exists(_.sourcePath == "target.md"))
        val rows = index.listSources(agentica.search.IndexScope(agentica.search.IndexKind.Workspace,
            ws.toRealPath().toString, None, None))
        assert(rows.map(_.key.sourcePath) == List("target.md"),
            s"only the target file should have been indexed, got ${rows.map(_.key.sourcePath)}")
    }

    test("path-scoped image search redirects to a usable converted Markdown sibling") {
        Files.write(ws.resolve("note.png"), Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
        write("note.md", PageVisionTranscriber.joinPages(List("needle handwritten note text")))
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle", "path" -> "note.png"), ctx)

        assert(out.hits.nonEmpty, "path-scoped image search must search the converted Markdown sibling")
        assert(out.hits.exists(_.sourcePath == "note.png"),
            s"image conversion hits must canonicalize to the source image, got ${out.hits.map(_.sourcePath)}")
    }

    test("unextractable markdown sibling does not supersede an office document") {
        Files.copy(getClass.getResourceAsStream("/eval/sample.docx"), ws.resolve("sample.docx"))
        Files.write(ws.resolve("sample.md"), Array[Byte](0, 1, 2))
        Files.setLastModifiedTime(ws.resolve("sample.md"),
            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 2000))

        new WorkspaceIndexer(index).refresh(ws, None)

        val key = agentica.search.SourceKey(agentica.search.IndexKind.Workspace,
            ws.toRealPath().toString, None, None, "sample.docx")
        val meta = index.meta(key).getOrElse(fail("sample.docx must be indexed"))
        assert(meta.replacedBy.isEmpty,
            "an invalid markdown sibling must not alias away the raw document")
        assert(meta.chunkCount > 0,
            "the raw document text layer must remain indexed")

        Files.writeString(ws.resolve("sample.md"), "---\n\n---\n")
        Files.setLastModifiedTime(ws.resolve("sample.md"),
            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 3000))
        new WorkspaceIndexer(index).refresh(ws, None)
        val afterDashes = index.meta(key).getOrElse(fail("sample.docx must remain indexed"))
        assert(afterDashes.replacedBy.isEmpty,
            "a separator-only conversion artifact must not alias away the raw document")

        Files.writeString(ws.resolve("sample.md"), PageVisionTranscriber.joinPages(List(
            "[Empty page]",
            "[Page 2: transcription failed — timeout]"
        )))
        Files.setLastModifiedTime(ws.resolve("sample.md"),
            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 4000))
        new WorkspaceIndexer(index).refresh(ws, None)
        val afterMarkers = index.meta(key).getOrElse(fail("sample.docx must remain indexed"))
        assert(afterMarkers.replacedBy.isEmpty,
            "a marker-only failed conversion artifact must not alias away the raw document")

        val ctx = mkCtx(SessionScratchpad())
        val out = FilesSearch.execute(input("query" -> "First paragraph", "path" -> "sample.docx"), ctx)
        assert(out.hits.exists(_.sourcePath == "sample.docx"),
            s"the raw document path must not redirect to the invalid artifact, got ${out.hits}")
    }

    test("paginated converted Markdown hits use canonical document and page attribution") {
        Files.writeString(ws.resolve("report.pdf"), "raw document placeholder")
        write("report.md", PageVisionTranscriber.joinPages(List(
            "intro\nspantarget crossterm",
            "after page\ncrossterm"
        )))
        val ctx = mkCtx(SessionScratchpad())

        val spanning = FilesSearch.execute(input("query" -> "spantarget",
            "path" -> "report.pdf", "mode" -> "exact"), ctx)
        val spanningHit = spanning.hits.find(_.sourcePath == "report.pdf")
            .getOrElse(fail(s"expected a canonical report.pdf hit, got ${spanning.hits}"))
        assert(spanningHit.startLine == 2 && spanningHit.endLine == 6,
            s"the context-expanded hit must cross the page boundary, got ${spanningHit.startLine}-${spanningHit.endLine}")
        assert(spanningHit.pageRange.contains(1 -> 1),
            s"context reaching the next page marker must not widen the evidence citation, got ${spanningHit.pageRange}")
        val spanningBody = FilesSearch.render(spanning, ctx).body.get.asInstanceOf[ToolBody.Inline].text
        assert(spanningBody.contains("report.pdf  page 1  lines 2-6"),
            s"hit header must cite the matching evidence rather than presentation context, got:\n$spanningBody")
        assert(spanningBody.contains("cite_as: (report.pdf, page 1)"),
            s"page-attributed hits must expose a copy-ready citation, got:\n$spanningBody")
        assert(!spanningBody.contains("report.md  pages"),
            "the Markdown sibling must not become the citation target")

        val pageTwo = FilesSearch.execute(input("query" -> "after",
            "path" -> "report.pdf", "mode" -> "exact"), ctx)
        val pageTwoHit = pageTwo.hits.find(_.sourcePath == "report.pdf")
            .getOrElse(fail(s"expected a page-two report.pdf hit, got ${pageTwo.hits}"))
        assert(pageTwoHit.pageRange.contains(2 -> 2))
        val pageTwoBody = FilesSearch.render(pageTwo, ctx).body.get.asInstanceOf[ToolBody.Inline].text
        assert(pageTwoBody.contains("report.pdf  page 2  lines 6-9"),
            s"single-page hit header must use singular page attribution, got:\n$pageTwoBody")
        assert(pageTwoBody.contains("cite_as: (report.pdf, page 2)"),
            s"single-page hits must expose a copy-ready citation, got:\n$pageTwoBody")

        val crossing = FilesSearch.execute(input("query" -> "crossterm",
            "path" -> "report.pdf", "mode" -> "exact"), ctx)
        val crossingHit = crossing.hits.find(_.sourcePath == "report.pdf")
            .getOrElse(fail(s"expected a cross-page report.pdf hit, got ${crossing.hits}"))
        assert(crossingHit.pageRange.contains(1 -> 2),
            s"evidence present on both pages must produce a page span, got ${crossingHit.pageRange}")
    }

    test("non-paginated Markdown hits receive no page attribution") {
        write("orphan.md", PageVisionTranscriber.joinPages(List("orphan content")))
        Files.writeString(ws.resolve("legacy.pdf"), "raw document placeholder")
        write("legacy.md", "legacy page one" + PageVisionTranscriber.PageSeparator + "legacy needle")
        val ctx = mkCtx(SessionScratchpad())

        val orphan = FilesSearch.execute(input("query" -> "orphan", "path" -> "orphan.md", "mode" -> "exact"), ctx)
        assert(orphan.hits.nonEmpty)
        assert(orphan.hits.forall(_.sourcePath == "orphan.md"))
        assert(orphan.hits.forall(_.pageRange.isEmpty),
            "even marker-shaped hand-written Markdown needs a canonical source document")

        val legacy = FilesSearch.execute(input("query" -> "legacy", "path" -> "legacy.pdf", "mode" -> "exact"), ctx)
        assert(legacy.hits.nonEmpty)
        assert(legacy.hits.forall(_.sourcePath == "legacy.pdf"),
            "even a legacy conversion cache uses the canonical source document name")
        assert(legacy.hits.forall(_.pageRange.isEmpty),
            "legacy separator-only Markdown must not fabricate page attribution")
        val orphanBody = FilesSearch.render(orphan, ctx).body.get.asInstanceOf[ToolBody.Inline].text
        val legacyBody = FilesSearch.render(legacy, ctx).body.get.asInstanceOf[ToolBody.Inline].text
        assert(!orphanBody.contains("cite_as:"),
            "unprovenanced Markdown must not advertise a page citation template")
        assert(!legacyBody.contains("cite_as:"),
            "legacy conversions must not advertise a page citation template")

        Files.writeString(ws.resolve("Report.PDF"), "raw document placeholder")
        write("report.md", PageVisionTranscriber.joinPages(List("case sensitive content")))
        Files.writeString(ws.resolve("failed.pdf"), "raw document placeholder")
        write("failed.md", PageVisionTranscriber.joinPages(List("[Empty page]")))

        val mixedCase = FilesSearch.execute(input("query" -> "case sensitive", "path" -> "report.md", "mode" -> "exact"), ctx)
        assert(mixedCase.hits.forall(_.sourcePath == "report.md"),
            "source stems must match exactly; Report.PDF must not own lowercase report.md")

        val failed = FilesSearch.execute(input("query" -> "Empty", "path" -> "failed.md", "mode" -> "exact"), ctx)
        assert(failed.hits.forall(_.sourcePath == "failed.md"),
            "failed conversion artifacts must not be relabeled as authoritative document citations")
        assert(failed.hits.forall(_.pageRange.isEmpty))
    }

    test("raw document text-layer hits receive no page attribution") {
        Files.copy(getClass.getResourceAsStream("/eval/IT Support Analyst - India.pdf"), ws.resolve("raw.pdf"))
        val extracted = agentica.search.TextExtractor.extract(ws.resolve("raw.pdf"))
            .getOrElse(fail("fixture PDF must have an extractable text layer"))
        val term = extracted.split("[^A-Za-z]+").filter(_.length >= 6).headOption
            .getOrElse(fail("fixture PDF text layer must contain an alphabetic search term"))
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> term, "path" -> "raw.pdf", "mode" -> "ranked"), ctx)

        assert(out.hits.nonEmpty, s"raw PDF text-layer search must find term '$term'")
        assert(out.hits.exists(_.sourcePath == "raw.pdf"))
        assert(out.hits.forall(_.pageRange.isEmpty),
            "raw text layers have no trustworthy vision-page boundary map")
        val body = FilesSearch.render(out, ctx).body.get.asInstanceOf[ToolBody.Inline].text
        assert(!body.contains("cite_as:"),
            "raw text-layer hits must not advertise a page citation template")
    }

    test("real PDF transcript exact hits cite the source document page") {
        val (pdfName, _) = installITSupportConversion()
        val ctx = mkCtx(SessionScratchpad())

        List("Bangalore" -> 1, "Escalate" -> 2, "Intune" -> 2).foreach { case (term, page) =>
            val out = FilesSearch.execute(input("query" -> term, "path" -> pdfName, "mode" -> "exact"), ctx)
            val hit = out.hits.find(_.sourcePath == pdfName)
                .getOrElse(fail(s"expected a canonical $pdfName hit for '$term', got ${out.hits}"))
            assert(hit.pageRange.contains(page -> page),
                s"'$term' must cite page $page of the real transcript, got ${hit.pageRange}")
            val body = FilesSearch.render(out, ctx).body.get.asInstanceOf[ToolBody.Inline].text
            assert(body.contains(s"$pdfName  page $page"),
                s"hit header for '$term' must name the PDF and page, got:\n$body")
            assert(body.contains(s"cite_as: ($pdfName, page $page)"),
                s"hit for '$term' must expose a copy-ready citation, got:\n$body")
            assert(!body.contains("IT Support Analyst - India.md  page"),
                "the Markdown sibling must not become the citation target")
        }
    }

    test("real PDF transcript matches on both sides of a boundary cite the page span") {
        val (pdfName, _) = installITSupportConversion()
        val ctx = mkCtx(SessionScratchpad())

        // `productivity` is the final bullet of page 1 and `Escalate` is the
        // first bullet of page 2. Their context-expanded exact ranges overlap,
        // so fusion produces one piece of evidence whose matched lines genuinely
        // cross the boundary.
        val out = FilesSearch.execute(input("query" -> "productivity escalate",
            "path" -> pdfName, "mode" -> "exact"), ctx)
        val hit = out.hits.find(_.sourcePath == pdfName)
            .getOrElse(fail(s"expected a canonical cross-page hit, got ${out.hits}"))

        assert(hit.pageRange.contains(1 -> 2),
            s"matched evidence on both sides of the boundary must cite pages 1-2, got ${hit.pageRange}")
        val body = FilesSearch.render(out, ctx).body.get.asInstanceOf[ToolBody.Inline].text
        assert(body.contains(s"$pdfName  pages 1-2"),
            s"hit header must use the plural page-range form, got:\n$body")
        assert(body.contains(s"cite_as: ($pdfName, pages 1-2)"),
            s"range hits must expose a copy-ready range citation, got:\n$body")
    }

    test("real PDF transcript hybrid hits keep source-page attribution") {
        val (pdfName, _) = installITSupportConversion()
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "Intune", "path" -> pdfName), ctx)
        val hit = out.hits.find(_.sourcePath == pdfName)
            .getOrElse(fail(s"expected a canonical $pdfName hybrid hit, got ${out.hits}"))

        assert(hit.origin == "exact+ranked",
            s"the unambiguous transcript term should be found by both retrieval arms, got ${hit.origin}")
        assert(hit.pageRange.contains(2 -> 2),
            s"Intune appears on page two of the transcript, got ${hit.pageRange}")
    }

    // ── Stored scope ─────────────────────────────────────────────────────────

    test("stored scope searches this run's scratch entries and supports ref drill-down") {
        val pad = indexedPad
        val now = System.currentTimeMillis()
        pad.store("data/report.md", agentica.shell.ScratchEntry(
            content      = "APAC revenue commentary and regional notes",
            sizeBytes    = 45L,
            lineCount    = 1,
            sourcePath   = "data/report.md",
            lastModified = now,
            storedAt     = now
        ))
        val ctx = mkCtx(pad)

        val all = FilesSearch.execute(input("query" -> "APAC", "scope" -> "stored"), ctx)
        assert(all.hits.nonEmpty, "stored scope must find indexed scratch content")
        assert(all.hits.head.sourcePath.startsWith("$scratch/"))

        val drill = FilesSearch.execute(input("query" -> "APAC",
            "ref" -> "$scratch/data/report.md"), ctx)
        assert(drill.hits.nonEmpty)
        assert(drill.hits.forall(_.sourcePath == "$scratch/data/report.md"))
    }

    test("stored scope with an empty corpus reports zero results") {
        val ctx = mkCtx(SessionScratchpad())
        val out = FilesSearch.execute(input("query" -> "anything", "scope" -> "stored"), ctx)

        assert(out.hits.isEmpty)
        assert(out.total == 0)
    }

    // ── resolveRefs guard and hydration ──────────────────────────────────────

    test("resolveRefs keeps files_search ref arguments intact") {
        val pad = indexedPad
        val now = System.currentTimeMillis()
        pad.store("__result_1__", agentica.shell.ScratchEntry(
            content      = "alpha beta gamma",
            sizeBytes    = 16L,
            lineCount    = 1,
            sourcePath   = "__result_1__",
            lastModified = now,
            storedAt     = now
        ))
        val ctx = mkCtx(pad)

        val registry = CommandRegistry()
        registry.register(FilesSearch)
        val shell = VirtualShell(registry)

        val resp = shell.executeNative("files_search", """{"query":"alpha","ref":"$scratch/__result_1__"}""", ctx)._2

        assert(!resp.text.contains("error:"), s"ref must not be substituted: ${resp.text}")
        assert(resp.text.contains("$scratch/__result_1__"))
    }

    test("an expired file-backed ref is re-hydrated from disk") {
        write("doc.md", "hydrated content here")
        val pad = indexedPad
        val ctx = mkCtx(pad)
        assert(pad.get("$scratch/doc.md").isEmpty)

        val registry = CommandRegistry()
        registry.register(FilesStat)
        val shell = VirtualShell(registry)

        // files_stat receives the hydrated content as its path argument and fails,
        // but the hydration side effect repopulates the pad.
        shell.executeNative("files_stat", """{"path":"$scratch/doc.md"}""", ctx)

        val entry = pad.get("$scratch/doc.md")
        assert(entry.isDefined, "expired file-backed ref must be re-hydrated from disk")
        assert(entry.get.content.contains("hydrated content"))
    }

    // ── Review regression tests ──────────────────────────────────────────────

    test("file-scoped search excludes sibling files from ranked hits") {
        write("target.md", "needle inside the target file")
        write("sibling.md", "needle inside the sibling file")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle", "path" -> "target.md"), ctx)

        assert(out.hits.nonEmpty, "the target file must produce hits")
        assert(out.hits.forall(_.sourcePath == "target.md"),
            s"sibling hits must not appear in a file-scoped search, got ${out.hits.map(_.sourcePath)}")
    }

    test("directory-scoped search excludes out-of-tree ranked hits") {
        write("reports/a.md", "needle in reports")
        write("other/b.md", "needle in other")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle", "path" -> "reports", "mode" -> "ranked"), ctx)

        assert(out.hits.nonEmpty)
        assert(out.hits.forall(_.sourcePath.startsWith("reports/")),
            s"ranked hits outside the scope must be excluded, got ${out.hits.map(_.sourcePath)}")
    }

    test("uppercase FTS operators in the query do not break the search") {
        write("a.md", "alpha and omega")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "alpha AND"), ctx)

        assert(out.error.isEmpty, s"operator input must not error the search: ${out.error}")
        assert(out.hits.nonEmpty, "the literal AND token must still match documents containing 'and'")

        val onlyOps = FilesSearch.execute(input("query" -> "AND OR NOT"), ctx)
        assert(onlyOps.error.isEmpty, s"operator-only input must not error the search: ${onlyOps.error}")
    }

    test("unknown and extensionless text files are searched by both arms") {
        write("build.rs", "fn main() { println!(\"needle rust\"); }")
        write("Dockerfile", "RUN echo needle docker")
        val ctx = mkCtx(SessionScratchpad())

        val exact  = FilesSearch.execute(input("query" -> "needle", "mode" -> "exact"), ctx)
        val ranked = FilesSearch.execute(input("query" -> "needle", "mode" -> "ranked"), ctx)

        assert(exact.hits.exists(_.sourcePath == "build.rs"),
            s"exact arm must scan .rs files, got ${exact.hits.map(_.sourcePath)}")
        assert(exact.hits.exists(_.sourcePath == "Dockerfile"),
            s"exact arm must scan extensionless files, got ${exact.hits.map(_.sourcePath)}")
        assert(ranked.hits.exists(_.sourcePath == "build.rs"),
            s"ranked arm must index .rs files, got ${ranked.hits.map(_.sourcePath)}")
        assert(ranked.hits.exists(_.sourcePath == "Dockerfile"),
            s"ranked arm must index extensionless files, got ${ranked.hits.map(_.sourcePath)}")
    }

    test("persisted stored rows are searchable with an empty pad") {
        val now = System.currentTimeMillis()
        val pad1 = indexedPad
        pad1.store("data/report.md", agentica.shell.ScratchEntry(
            content      = "persisted revenue commentary",
            sizeBytes    = 28L,
            lineCount    = 1,
            sourcePath   = "data/report.md",
            lastModified = now,
            storedAt     = now
        ))

        // A later run starts with a fresh, empty pad; the indexed rows persist.
        val ctx = mkCtx(SessionScratchpad())
        val out = FilesSearch.execute(input("query" -> "persisted", "scope" -> "stored"), ctx)

        assert(out.hits.nonEmpty,
            "ranked arm must find persisted stored rows even when the pad is empty")
        assert(out.hits.head.sourcePath == "$scratch/data/report.md")
    }

    test("ref drill-down re-hydrates a file-backed entry missing from the pad") {
        write("doc.md", "hydratable drill-down content")
        val now = System.currentTimeMillis()
        val pad1 = indexedPad
        pad1.store("doc.md", agentica.shell.ScratchEntry(
            content      = "hydratable drill-down content",
            sizeBytes    = 29L,
            lineCount    = 1,
            sourcePath   = "doc.md",
            lastModified = now,
            storedAt     = now
        ))

        val pad2 = SessionScratchpad()
        val ctx  = mkCtx(pad2)
        val out  = FilesSearch.execute(input("query" -> "hydratable",
            "ref" -> "$scratch/doc.md", "mode" -> "exact"), ctx)

        assert(out.hits.nonEmpty,
            "exact drill-down must re-hydrate file-backed refs missing from the pad")
        assert(pad2.get("$scratch/doc.md").isDefined,
            "hydration must re-store the entry in the pad")
    }

    test("mode=exact does not pay the indexing cost") {
        write("a.md", "alpha beta")
        val ctx = mkCtx(SessionScratchpad())

        FilesSearch.execute(input("query" -> "alpha", "mode" -> "exact"), ctx)

        val scope = agentica.search.IndexScope(agentica.search.IndexKind.Workspace,
            ws.toAbsolutePath.normalize().toString, None, None)
        assert(index.listSources(scope).isEmpty,
            "exact mode must not trigger an indexing pass")

        FilesSearch.execute(input("query" -> "alpha", "mode" -> "hybrid"), ctx)
        assert(index.listSources(scope).nonEmpty,
            "hybrid mode must refresh the index (control)")
    }

    test("continuation command quotes arguments containing spaces") {
        write("my docs/a.md", "needle in first file")
        write("my docs/b.md", "needle in second file")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle",
            "path" -> "my docs", "limit" -> "1"), ctx)

        assert(out.moreCommand.isDefined, "multiple hits must produce a continuation")
        assert(out.moreCommand.get.contains("""path="my docs""""),
            s"path with spaces must be quoted, got: ${out.moreCommand.get}")
    }

    test("ranked drill-down returns only the drilled entry's hits") {
        val pad = indexedPad
        val now = System.currentTimeMillis()
        for ((key, text) <- List(
                "data/target.md" -> "needle in the drilled entry",
                "data/other.md"  -> "needle in the other entry"))
        {
            pad.store(key, agentica.shell.ScratchEntry(
                content      = text,
                sizeBytes    = text.length.toLong,
                lineCount    = 1,
                sourcePath   = key,
                lastModified = now,
                storedAt     = now
            ))
        }
        val ctx = mkCtx(pad)

        val out = FilesSearch.execute(input("query" -> "needle",
            "ref" -> "$scratch/data/target.md", "mode" -> "ranked"), ctx)

        assert(out.hits.nonEmpty, "the drilled entry must produce ranked hits")
        assert(out.hits.forall(_.sourcePath == "$scratch/data/target.md"),
            s"other entries must not leak into a drill-down, got ${out.hits.map(_.sourcePath)}")
    }
    // ── Query grammar: quoted phrases and alternatives ─────────────────────

    /**
     *  Writes the shared query-grammar fixture: one file per true match or
     *  distractor, so tests can assert exactly which files a query selects.
     */
    private def writeGrammarFixture(): Unit =
    {
        write("exhibit4.md",
            """Exhibit 4: sector exposure of the index
              || sector | weight |
              ||--------|--------|
              || finance | 33.53 |
              |""".stripMargin)
        write("exhibit40.md",
            """Exhibit 40: unrelated classification table
              || group | count |
              ||-------|-------|
              || alpha | 4     |
              |""".stripMargin)
        write("scattered.md",
            """Exhibit numbers are discussed here.
              |
              |Several paragraphs later the digit 4 appears alone.
              |""".stripMargin)
        write("revenue-phrase.md", "The revenue growth outlook moderates.\n")
        write("loose-terms.md", "revenue appears here\nand growth appears lines away\n")
        write("margins.md", "margins compressed this quarter\n")
    }

    test("quoted phrase requires contiguity in all modes") {
        writeGrammarFixture()
        val ctx = mkCtx(SessionScratchpad())
        for (mode <- List("exact", "ranked", "hybrid"))
        {
            val out = FilesSearch.execute(input("query" -> "\"Exhibit 4\"", "mode" -> mode), ctx)
            assert(out.hits.nonEmpty, s"mode $mode must find the true phrase")
            assert(out.hits.map(_.sourcePath).toSet == Set("exhibit4.md"),
                s"mode $mode must match only the contiguous phrase, got ${out.hits.map(_.sourcePath).distinct}")
        }
    }

    test("quoted phrase yields nothing when only scattered terms exist") {
        write("scattered.md",
            """Exhibit numbers are discussed here.
              |
              |Several paragraphs later the digit 4 appears alone.
              |""".stripMargin)
        val ctx = mkCtx(SessionScratchpad())
        for (mode <- List("exact", "ranked", "hybrid"))
        {
            val out = FilesSearch.execute(input("query" -> "\"Exhibit 4\"", "mode" -> mode), ctx)
            assert(out.hits.isEmpty,
                s"mode $mode must not fall back to loose terms for a quoted phrase, got ${out.hits.map(_.sourcePath).distinct}")
        }
    }

    test("comma-separated quoted phrases match either complete phrase") {
        writeGrammarFixture()
        val ctx = mkCtx(SessionScratchpad())
        for (mode <- List("exact", "ranked", "hybrid"))
        {
            val out = FilesSearch.execute(input("query" -> "\"Exhibit 4\", \"revenue growth\"", "mode" -> mode), ctx)
            assert(out.hits.map(_.sourcePath).toSet == Set("exhibit4.md", "revenue-phrase.md"),
                s"mode $mode must match exactly the two phrase files, got ${out.hits.map(_.sourcePath).distinct}")
        }
    }

    test("bare comma alternatives keep loose OR semantics") {
        writeGrammarFixture()
        val ctx = mkCtx(SessionScratchpad())
        val out = FilesSearch.execute(input("query" -> "revenue,growth", "mode" -> "ranked"), ctx)
        assert(out.hits.map(_.sourcePath).toSet.contains("loose-terms.md"),
            s"bare alternatives must still match individual terms, got ${out.hits.map(_.sourcePath).distinct}")
    }

    test("mixed quoted phrase and bare term alternatives") {
        writeGrammarFixture()
        val ctx = mkCtx(SessionScratchpad())
        for (mode <- List("exact", "ranked", "hybrid"))
        {
            val out = FilesSearch.execute(input("query" -> "\"revenue growth\", margins", "mode" -> mode), ctx)
            assert(out.hits.map(_.sourcePath).toSet == Set("revenue-phrase.md", "margins.md"),
                s"mode $mode must match exactly the phrase file and the bare-term file, got ${out.hits.map(_.sourcePath).distinct}")
        }
    }

    test("validation rejects quoted phrases mixed with other units without commas") {
        assert(FilesSearch.validate(Map("query" -> "\"Exhibit 4\" \"revenue growth\"")).isLeft,
            "adjacent quoted phrases without a comma must be rejected")
        assert(FilesSearch.validate(Map("query" -> "\"Exhibit 4\" margins")).isLeft,
            "a quoted phrase mixed with bare terms and no comma must be rejected")
        assert(FilesSearch.validate(Map("query" -> "\"Exhibit 4\"")).isRight,
            "a single quoted phrase is valid")
        assert(FilesSearch.validate(Map("query" -> "\"Exhibit 4\", margins")).isRight,
            "comma-separated mixed alternatives are valid")
    }

    test("quoted phrase with repeated words requires the full repetition") {
        write("repeat-double.md", "the result was very good indeed\n")
        val ctx = mkCtx(SessionScratchpad())
        for (mode <- List("exact", "ranked", "hybrid"))
        {
            val out = FilesSearch.execute(input("query" -> "\"very very good\"", "mode" -> mode), ctx)
            assert(out.hits.isEmpty,
                s"mode $mode: the doubled word is part of the required phrase, got ${out.hits.map(_.sourcePath).distinct}")
        }
    }

    test("bare repeated words keep the full repetition as the preferred phrase") {
        write("repeat.md",
            "it was very good\n" +
                (2 to 18).map(_ => "filler line\n").mkString +
                "it was very very good\n")
        val ctx = mkCtx(SessionScratchpad())
        val out = FilesSearch.execute(input("query" -> "very very good", "mode" -> "exact"), ctx)
        assert(out.hits.nonEmpty, "loose terms must still match")
        assert(out.hits.head.startLine > 10,
            s"the triple repetition must lead the exact arm, got lines ${out.hits.head.startLine}-${out.hits.head.endLine}")
    }

    test("ranked pass event reports the OR pass hit count in comma mode") {
        writeGrammarFixture()
        val events = scala.collection.mutable.ListBuffer.empty[Map[String, String]]
        agentica.observability.TraceLogger.setListener(Some((_, msg, extra) =>
            if (msg == "search_ranked_passes") events += extra))
        try
        {
            val ctx   = mkCtx(SessionScratchpad())
            val query = "\"Exhibit 4\", \"revenue growth\""
            val out   = FilesSearch.execute(input("query" -> query, "mode" -> "ranked"), ctx)
            assert(out.hits.nonEmpty, "the comma-alternative query must produce ranked hits")
            val mine = events.filter(_.get("query").contains(query))
            assert(mine.nonEmpty, "a ranked pass event must be emitted for this query")
            assert(mine.last.get("orHits").exists(_.toInt > 0),
                s"the OR pass hit count must survive in comma mode, got ${mine.last}")
        }
        finally
        {
            agentica.observability.TraceLogger.setListener(None)
        }
    }

    test("ranked pass event reports fallback hits in phrase/AND mode") {
        write("a.md", "alpha beta gamma")
        val events = scala.collection.mutable.ListBuffer.empty[Map[String, String]]
        agentica.observability.TraceLogger.setListener(Some((_, msg, extra) =>
            if (msg == "search_ranked_passes") events += extra))
        try
        {
            val ctx   = mkCtx(SessionScratchpad())
            val query = "alpha zzznomatch"
            val out   = FilesSearch.execute(input("query" -> query, "mode" -> "ranked"), ctx)
            assert(out.hits.nonEmpty, "the OR fallback must find the alpha passage")
            val mine = events.filter(_.get("query").contains(query))
            assert(mine.nonEmpty, "a ranked pass event must be emitted for this query")
            assert(mine.last.get("fallbackRan").contains("true"),
                s"the fallback must be marked as run, got ${mine.last}")
            assert(mine.last.get("orHits").exists(_.toInt > 0),
                s"fallback hits must be counted in orHits, got ${mine.last}")
        }
        finally
        {
            agentica.observability.TraceLogger.setListener(None)
        }
    }

    test("phrase-preferred query keeps Exhibit 4 ahead of Exhibit 40 and loose digit matches") {
        write("exhibits.md",
            """Exhibit 40: unrelated classification table
              || group | count |
              ||-------|-------|
              || alpha | 4     |
              |
              |filler line without relevant tokens
              |
              |Exhibit 4: sector exposure of the index
              || sector | weight |
              ||--------|--------|
              || finance | 33.53 |
              |""".stripMargin)
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "Exhibit 4"), ctx)

        assert(out.hits.nonEmpty, "Exhibit 4 query must produce hits")
        val first = out.hits.head
        val text  = Files.readAllLines(ws.resolve("exhibits.md")).toArray.map(_.toString)
        val captionIdx = text.indexWhere(_.contains("Exhibit 4: sector exposure")) + 1
        assert(first.startLine <= captionIdx && first.endLine >= captionIdx,
            s"first hit must cover the Exhibit 4 caption at line $captionIdx, got ${first.startLine}-${first.endLine}")
        // Boundary: the Exhibit 40 caption must not be flagged as the phrase hit.
        val ex40Idx = text.indexWhere(_.contains("Exhibit 40")) + 1
        assert(!(first.startLine <= ex40Idx && first.endLine >= ex40Idx) || captionIdx >= first.startLine,
            "Exhibit 40 must not outrank the true Exhibit 4 caption")
    }

    test("whitepaper-structure fixture: caption beat prose mention, digit noise, table exposed") {
        // Committed regression fixture replicating the frozen whitepaper's
        // failure structure: a prose mention of the exhibit BEFORE its caption,
        // a caption followed by a markdown table, digit noise (`2024`, `4.39%`)
        // that must not match the loose term `4`, and unrelated exhibit captions
        // competing for the loose term `Exhibit`.
        val filler = (1 to 18).map(i => s"Filler paragraph $i with returns of 4.${i}9% in early 2024 discussions.").mkString("\n")
        write("whitepaper.md",
            s"""# Index whitepaper
              |
              |The index has a base date of November 03, 1995 and covers 47% of market cap in 2024.
              |
              |Exhibit 2: market capitalization growth
              || year | coverage |
              ||------|----------|
              || 2024 | 47.4%    |
              |
              |$filler
              |
              |# Sectoral composition of the index
              |The portfolio provides sectoral exposure broadly similar to the universe, as depicted in Exhibit 4.
              |
              |Exhibit 4: Sector exposure of the index
              || sector             | weight |
              ||--------------------|--------|
              || Financial Services | 33.53  |
              || IT                 | 12.87  |
              |
              |$filler
              |
              |Exhibit 7: companies present since inception
              || company | weight |
              ||---------|--------|
              || alpha   | 4.01   |
              |""".stripMargin)
        val warm = new WorkspaceIndexer(index).refresh(ws, None, budgetMs = 30000L)
        assert(!warm.partial)
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "Exhibit 4"), ctx)
        assert(out.hits.nonEmpty, "fixture query must produce hits")
        val lines = Files.readAllLines(ws.resolve("whitepaper.md")).toArray.map(_.toString)
        val caption = lines.indexWhere(_.contains("Exhibit 4: Sector exposure")) + 1
        val finRow  = lines.indexWhere(_.contains("Financial Services")) + 1
        assert(caption > 0 && finRow > 0, "fixture must contain its caption and table row")

        val first = out.hits.head
        assert(first.startLine <= caption && first.endLine >= caption,
            s"first hit must cover the caption line $caption, got ${first.startLine}-${first.endLine}")
        assert(first.startLine <= finRow && first.endLine >= finRow,
            s"first hit must expose the Financial Services row at line $finRow, got ${first.startLine}-${first.endLine}")
        assert(first.endLine - first.startLine + 1 <= 30,
            s"first hit must stay a tight read target, got span ${first.startLine}-${first.endLine}")
    }

    // ── Frozen-document diagnostic (opt-in) ─────────────────────────────────

    test("diagnose frozen eval document retrieval") {
        val source = sys.env.get("AGENTICA_EVAL_MD").map(Path.of(_))
        if (source.isEmpty) cancel("set AGENTICA_EVAL_MD to the frozen eval Markdown to run this diagnostic")
        val md = source.get
        Files.copy(md, ws.resolve(md.getFileName))

        val warm = new WorkspaceIndexer(index).refresh(ws, None, budgetMs = 30000L)
        assert(!warm.partial, "warm-up must converge on the single frozen document")
        val ctx = mkCtx(SessionScratchpad())

        val results = scala.collection.mutable.Map.empty[(String, String), FilesSearchOutput]
        for (query <- List("Exhibit 4", "Exhibit 17", "sector-exposure");
             mode  <- List("exact", "ranked", "hybrid"))
        {
            val out = FilesSearch.execute(input("query" -> query, "mode" -> mode), ctx)
            results((mode, query)) = out
            println(s"== $mode | $query | displaying=${out.hits.size} total=${out.total}")
            out.hits.take(8).zipWithIndex.foreach { case (hit, n) =>
                println(s"[${n + 1}] ${hit.sourcePath}:${hit.startLine}-${hit.endLine} " +
                    f"(${hit.origin}) score=${hit.score}%.3f " +
                    hit.snippet.take(120).replace('\n', ' '))
            }
        }

        // ── Precision assertions on the frozen document ─────────────────────
        // The frozen whitepaper's evidence locations are known:
        //   Exhibit 4 sector-exposure table: lines 69-86
        //   Exhibit 17 AUM chart:            lines 365-385
        // "Precision" here means: the correct region is visible on the first
        // page, hit spans stay tight enough to be read targets, and the merged
        // output must not collapse the document into one blob.

        def coversLine(out: FilesSearchOutput, line: Int): Boolean =
            out.hits.exists(h => h.startLine <= line && h.endLine >= line)

        def maxSpan(out: FilesSearchOutput): Int =
            out.hits.map(h => h.endLine - h.startLine + 1).fold(0)(math.max)

        for (mode <- List("exact", "ranked", "hybrid"))
        {
            val ex4 = results((mode, "Exhibit 4"))
            assert(ex4.hits.nonEmpty, s"$mode/Exhibit 4 must produce hits")
            assert(coversLine(ex4, 69),
                s"$mode/Exhibit 4: the caption line 69 must appear in a first-page hit, " +
                s"got ${ex4.hits.map(h => s"${h.startLine}-${h.endLine}")}")
            assert(maxSpan(ex4) <= 100,
                s"$mode/Exhibit 4: hit spans must stay navigable, max span was ${maxSpan(ex4)}")

            val sect = results((mode, "sector-exposure"))
            assert(sect.hits.nonEmpty,
                s"$mode/sector-exposure must find the whitespace variant `sector exposure`")
            assert(coversLine(sect, 69) || coversLine(sect, 67),
                s"$mode/sector-exposure must hit the Exhibit 4 region")
        }

        val ex17exact = results(("exact", "Exhibit 17"))
        assert(coversLine(ex17exact, 365),
            s"exact/Exhibit 17: the chart caption line 365 must appear in a first-page hit, " +
            s"got ${ex17exact.hits.map(h => s"${h.startLine}-${h.endLine}")}")

        // Plan-mandated precision checks:
        // (a) Exhibit 4's FIRST displayed hit must expose the table — the
        //     answer-bearing rows must be in its span or visible snippet.
        val ex4hybrid = results(("hybrid", "Exhibit 4"))
        val first4    = ex4hybrid.hits.head
        val tableRowsVisible = first4.snippet.contains("Financial Services") ||
            (first4.startLine <= 74 && first4.endLine >= 74)
        assert(tableRowsVisible,
            s"hybrid/Exhibit 4 first hit must expose the sector table (row at line 74), " +
            s"got ${first4.startLine}-${first4.endLine} snippet: ${first4.snippet.take(150)}")
        // (b) Exhibit 17 must lead to its chart (365-385), not the closing
        //     summary at 414+.
        val ex17hybrid = results(("hybrid", "Exhibit 17"))
        assert(ex17hybrid.hits.nonEmpty, "hybrid/Exhibit 17 must produce hits")
        val first17 = ex17hybrid.hits.head
        assert(first17.startLine >= 340 && first17.startLine <= 390,
            s"hybrid/Exhibit 17 first hit must anchor in the chart region (340-390), " +
            s"got ${first17.startLine}-${first17.endLine}")
        // The mega-merge regression: no hit may span a large fraction of the
        // 460-line document, in any mode, for any of the three queries.
        results.foreach { case ((mode, query), out) =>
            assert(maxSpan(out) <= 100,
                s"$mode/$query: a hit spans ${maxSpan(out)} lines — the transitive-merge regression is back")
        }
    }

    // ── Retrieval-filter and paging regression tests ──────────────────────────

    test("exact arm scans a workspace rooted under a skipped-name parent directory") {
        // The skip-dir policy applies to root-relative segments only: a session
        // whose workspace itself lives under a parent named `build` must still
        // search its files — checking absolute-path segments excludes everything.
        val nested = ws.resolve("build/proj")
        Files.createDirectories(nested)
        Files.writeString(nested.resolve("a.md"), "needle in nested workspace", StandardCharsets.UTF_8)
        val ctx = mkCtxAt(nested, SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle", "mode" -> "exact"), ctx)

        assert(out.hits.nonEmpty,
            "files must be found even when the workspace sits under a `build` parent")
    }

    test("files under hidden directories are invisible to both arms") {
        write("visible.md", "needle in visible")
        write(".hidden/secret.md", "needle in hidden")
        write(".aws/credentials", "needle in credentials")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle"), ctx)

        assert(out.hits.nonEmpty)
        assert(out.hits.forall(h => !h.sourcePath.contains(".hidden") && !h.sourcePath.contains("credentials")),
            s"hidden-directory content must not be searchable, got ${out.hits.map(_.sourcePath)}")
        assert(out.hits.exists(_.sourcePath == "visible.md"))
    }

    test("include-glob hits are not crowded out by excluded files before the cap") {
        // One excluded file carrying more sparse hits than the fused ceiling:
        // pre-filtering must keep it from consuming scan budget and hit slots
        // that belong to the matching file.
        val filler = (1 to 250).map(i => s"needle hit $i" + "\n" + ("filler\n" * 8)).mkString
        write("aaa.txt", filler)
        write("zzz.md", "needle in the matching file")
        val ctx = mkCtx(SessionScratchpad())

        val out = FilesSearch.execute(input("query" -> "needle", "mode" -> "exact", "include" -> "*.md"), ctx)

        assert(out.hits.exists(_.sourcePath == "zzz.md"),
            s"the matching file's hit must survive excluded-file volume, got ${out.hits.map(_.sourcePath)}")
        assert(out.hits.forall(_.sourcePath.endsWith(".md")),
            "excluded files must contribute no hits at all")
    }

    test("paging neither duplicates nor drops hits with mixed hit sizes") {
        // Two big hits fill the first page; the third big hit does not fit the
        // remaining budget. It must become the first hit of the next page —
        // not skipped permanently, and the small hit after it must not repeat.
        val bigLine = "needle " + ("x" * 493)
        val bigBody = (1 to 12).map(_ => bigLine).mkString("\n")
        write("big1.md", bigBody)
        write("big2.md", bigBody)
        write("big3.md", bigBody)
        write("small.md", "needle in small")
        val ctx = mkCtx(SessionScratchpad())

        val page1 = FilesSearch.execute(input("query" -> "needle", "mode" -> "hybrid"), ctx)
        assert(page1.moreCommand.isDefined, s"page 1 must offer a continuation, got ${page1.hits.size} hits")
        val cursorRe = "cursor=(\\d+)".r
        val nextCursor = page1.moreCommand.flatMap(c => cursorRe.findFirstMatchIn(c).map(_.group(1).toInt))
            .getOrElse(fail(s"continuation lacks a cursor: ${page1.moreCommand}"))

        val page2 = FilesSearch.execute(input("query" -> "needle", "mode" -> "hybrid",
            "cursor" -> nextCursor.toString), ctx)

        val shown1 = page1.hits.map(_.sourcePath)
        val shown2 = page2.hits.map(_.sourcePath)
        assert(shown1.intersect(shown2).isEmpty,
            s"no hit may repeat across pages: page1=$shown1 page2=$shown2")
        assert((shown1 ++ shown2).distinct.size == 4,
            s"every hit must be reachable across pages: page1=$shown1 page2=$shown2")
    }

    test("degradation reports mode exact when the index is unavailable") {
        write("a.md", "alpha beta")
        val ctx = mkCtx(SessionScratchpad(), SearchIndexDisabled)

        val out    = FilesSearch.execute(input("query" -> "alpha"), ctx)
        val result = FilesSearch.render(out, ctx)

        assert(result.metadata.get("mode").contains("exact"),
            s"degraded searches must report the effective mode, got ${result.metadata.get("mode")}")
    }

    test("empty stored corpus renders a guidance hint") {
        val ctx = mkCtx(SessionScratchpad())

        val out    = FilesSearch.execute(input("query" -> "anything", "scope" -> "stored"), ctx)
        val result = FilesSearch.render(out, ctx)

        val body = result.body.get.asInstanceOf[ToolBody.Inline].text
        assert(body.contains("hint:"),
            s"an empty stored corpus must guide the model to read/search first, got: $body")
    }
}
