package agentica.tools.files

import agentica.doc.{DocumentProvenance, PageBoundary, PageVisionTranscriber}
import agentica.shell.{PathSandbox, ScratchEntry}
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ErrorCode, ExecutionContext, FilesError, ToolBody, ToolResult, ToolStatus}
import agentica.tools.Tool
import agentica.shell.Presentation
import java.nio.file.{Files, NoSuchFileException}
import java.nio.file.attribute.BasicFileAttributes
import scala.collection.immutable.ListMap
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*


/**
 *  Validated input for [[FilesRead]].
 *  @param path      Absolute resolved path to the file to read.
 *  @param lineRange Optional `(start, end)` 1-based inclusive line range.
 */
case class FilesReadInput(path: java.nio.file.Path, lineRange: Option[(Int, Int)])

/**
 *  Raw output of [[FilesRead.execute]].
 *  @param content      Full (or range-sliced) text content; meaningful only when `error` is `None`.
 *  @param sizeBytes    File size in bytes.
 *  @param totalLines   Total line count of the full file.
 *  @param truncated    Whether a `lines=` range was applied.
 *  @param sourcePath   Relative source path (relative to rootPath).
 *  @param lastModified File's `lastModifiedTime` at read time (epoch ms).
 *  @param error          `None` on success; `Some(e)` on failure.
 *  @param displayContent Model-visible content with page anchors when paginated;
 *                        `None` means `content` is presented unchanged.
 *  @param citationPath   Canonical original document path when page provenance exists.
 */
case class FilesReadOutput(
    content:        String,
    sizeBytes:      Long,
    totalLines:     Int,
    truncated:      Boolean,
    sourcePath:     String,
    lastModified:   Long,
    error:          Option[FilesError] = None,
    displayContent: Option[String]     = None,
    citationPath:   Option[String]     = None
)

/**
 *  Implements the `files_read` command.
 *  Reads a workspace file and returns its content inline if it fits within the body
 *  budget, otherwise stores it in the session scratchpad and returns a ref.
 *  Staleness is checked against the scratchpad before re-reading.
 */
object FilesRead extends Tool[FilesReadInput, FilesReadOutput]
{

    /**
     *  Canonical tool name.
     */
    val name: String = "files_read"

    /**
     *  Argument schema for help generation and system-prompt tool index.
     */
    val schema: CommandSchema = CommandSchema(
        fullName = "files_read",
        summary  = "Read a workspace file; large files are stored in the scratchpad — use files_search to locate a section, then lines= to read it",
        args     = List(
            ArgSpec("path",  "Relative path to the file within the workspace", required = true),
            ArgSpec("lines", "Optional line range, e.g. 270-285 — use after files_search to read the located section of a large file", required = false)
        ),
        example  = """files_read path=src/main.scala lines=1-50"""
    )

    /**
     *  Validates and resolves the `path` and optional `lines` arguments.
     *  @param args  Raw key-value argument map from the tokenizer.
     *  @return      Validated input or an [[ArgError]].
     */
    def validate(args: Map[String, String]): Either[ArgError, FilesReadInput] =
    {
        args.get("path") match
        {
            case None =>
                Left(ArgError("Missing required argument: path", Some("path")))
            case Some(rawPath) =>
                val lineRange = args.get("lines") match
                {
                    case None => Right(None)
                    case Some(spec) =>
                        spec.split('-') match
                        {
                            case Array(s, e) =>
                                (s.toIntOption, e.toIntOption) match
                                {
                                    case (Some(start), Some(end)) if start >= 1 && end >= start =>
                                        Right(Some((start, end)))
                                    case _ =>
                                        Left(ArgError(s"lines must be in format start-end (e.g. 1-50), got: '$spec'", Some("lines")))
                                }
                            case _ =>
                                Left(ArgError(s"lines must be in format start-end (e.g. 1-50), got: '$spec'", Some("lines")))
                        }
                }
                lineRange.map(lr => FilesReadInput(java.nio.file.Paths.get(rawPath), lr))
        }
    }

    /**
     *  Reads the file, applying the optional line range.
     *  Checks the scratchpad for a fresh cached entry before reading from disk.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Raw file output.
     */
    def execute(input: FilesReadInput, ctx: ExecutionContext): FilesReadOutput =
    {
        val rootStr  = ctx.session.rootPath.getOrElse("")
        val rootPath = java.nio.file.Paths.get(rootStr).toAbsolutePath.normalize()
        PathSandbox.resolve(rootStr, input.path.toString) match
        {
            case Left(_) =>
                FilesReadOutput("", 0, 0, false, input.path.toString, 0, Some(FilesError.PathEscaped))
            case Right(rawResolved) =>
                // If the path points to a document file (.pdf/.docx/.pptx) and a sibling .md
                // exists (produced by the read_*_to_markdown tools), read the .md instead.
                val isDoc = Files.exists(rawResolved) && Files.isRegularFile(rawResolved) &&
                    DocumentProvenance.isOfficeDocument(rawResolved)
                val mdSibling = if (isDoc) DocumentProvenance.markdownSiblingFor(rawResolved).filter(Files.exists(_)) else None
                val resolved  = mdSibling.getOrElse(rawResolved)
                val citationPath =
                    if (isDoc)
                        mdSibling.flatMap { md =>
                            DocumentProvenance.uniqueSourceForMarkdown(md)
                                .filter(source => source.toAbsolutePath.normalize() == rawResolved.toAbsolutePath.normalize())
                                .filter(source => DocumentProvenance.isUsableConversionFor(md, source))
                                .map(_ => workspaceRelative(rootPath, rawResolved))
                        }
                    else DocumentProvenance.uniqueSourceForMarkdown(rawResolved)
                        .filter(source => DocumentProvenance.isUsableConversionFor(rawResolved, source))
                        .map(source => workspaceRelative(rootPath, source))
                val sourcePath = workspaceRelative(rootPath, resolved)
                readFromDisk(input, ctx, resolved, sourcePath, citationPath)
        }
    }

    /**
     *  Reads file content from disk, checking the scratchpad cache first.
     *  @param input      Validated read input.
     *  @param ctx        Runtime execution context.
     *  @param resolved   Resolved absolute path within the sandbox.
     *  @param sourcePath Path relative to the workspace root.
     *  @return           Read output with content or a typed error.
     */
    private def readFromDisk(
        input:        FilesReadInput,
        ctx:          ExecutionContext,
        resolved:     java.nio.file.Path,
        sourcePath:   String,
        citationPath: Option[String]
    ): FilesReadOutput =
    {
        try
        {
            val attrs        = Files.readAttributes(resolved, classOf[BasicFileAttributes])
            val lastModified = attrs.lastModifiedTime().toMillis
            val sizeBytes    = attrs.size()

            // Check scratchpad for a fresh cached entry (no range requested)
            val fromCache: Option[FilesReadOutput] =
                if (input.lineRange.isEmpty && !ctx.scratchpad.isStale(sourcePath, lastModified))
                {
                    ctx.scratchpad.get(s"$$scratch/$sourcePath").map { entry =>
                        val cached = FilesReadOutput(
                            content      = entry.content,
                            sizeBytes    = entry.sizeBytes,
                            totalLines   = entry.lineCount,
                            truncated    = false,
                            sourcePath   = sourcePath,
                            lastModified = lastModified
                        )
                        withAttribution(cached, entry.content.split("\n", -1).toIndexedSeq, None, citationPath)
                    }
                }
                else None

            fromCache match
            {
                case Some(cached) => cached
                case None =>
                    val allLines   = Files.readAllLines(resolved)
                    val totalLines = allLines.size()

                    val (lines, truncated) = input.lineRange match
                    {
                        case None =>
                            (allLines, false)
                        case Some((start, end)) =>
                            val sl = allLines.subList(
                                Math.max(0, start - 1),
                                Math.min(totalLines, end)
                            )
                            (sl, true)
                    }

                    val content = lines.toArray.mkString("\n")
                    val output = FilesReadOutput(
                        content      = content,
                        sizeBytes    = sizeBytes,
                        totalLines   = totalLines,
                        truncated    = truncated,
                        sourcePath   = sourcePath,
                        lastModified = lastModified
                    )
                    withAttribution(output, allLines.asScala.toIndexedSeq, input.lineRange, citationPath)
            }
        }
        catch
        {
            case _: NoSuchFileException =>
                FilesReadOutput("", 0, 0, false, sourcePath, 0, Some(FilesError.NotFound))
            case ex: Exception =>
                FilesReadOutput("", 0, 0, false, sourcePath, 0, Some(FilesError.IoError(ex.getMessage)))
        }
    }

    /**
     *  Workspace-relative display path with stable forward slashes.
     */
    private def workspaceRelative(rootPath: java.nio.file.Path, path: java.nio.file.Path): String =
        rootPath.relativize(path).toString.replace('\\', '/')

    /**
     *  Adds canonical citation metadata and a model-visible paginated rendering when
     *  the served Markdown has trustworthy page markers. The raw `content` remains
     *  byte-for-byte file text for scratchpad caching; only `displayContent` carries
     *  presentation anchors.
     */
    private def withAttribution(
        output:       FilesReadOutput,
        lines:        IndexedSeq[String],
        lineRange:    Option[(Int, Int)],
        citationPath: Option[String]
    ): FilesReadOutput =
    {
        citationPath match
        {
            case Some(canonical) =>
                val canonicalOutput = output.copy(citationPath = Some(canonical))
                PageVisionTranscriber.pageBoundaries(lines.mkString("\n")) match
                {
                    case Some(boundaries) if boundaries.nonEmpty =>
                        canonicalOutput.copy(
                            displayContent = Some(annotatePages(lines, lineRange, boundaries, canonical))
                        )
                    case _ => canonicalOutput
                }
            case None => output
        }
    }

    /**
     *  Renders a full or ranged view of paginated Markdown. Canonical HTML-comment
     *  markers are replaced one-for-one by visible `[Page N]` anchors, and a range
     *  that starts after a page boundary is prefixed with a continuation indicator.
     */
    private def annotatePages(lines: IndexedSeq[String], lineRange: Option[(Int, Int)],
                              boundaries: List[PageBoundary], citationPath: String): String =
    {
        if (lines.isEmpty) return ""
        val total = lines.length
        val start = lineRange.map(_._1).getOrElse(1)
        val end   = lineRange.map { case (_, e) => math.min(e, total) }.getOrElse(total)
        if (start > end) return ""

        val boundaryStarts = boundaries.map(b => b.startLine -> b.pageNumber).toMap
        val startsMidPage  = boundaries.exists(b => start > b.startLine && start <= b.endLine)
        val rendered       = ListBuffer.empty[String]
        if (startsMidPage)
        {
            val page = boundaries.find(b => start > b.startLine && start <= b.endLine).get.pageNumber
            rendered += s"(-- continued from page $page · cite as: ($citationPath, page $page) --)"
        }
        for (lineNo <- start to end)
        {
            boundaryStarts.get(lineNo) match
            {
                case Some(page) => rendered += s"[Page $page · cite as: ($citationPath, page $page)]"
                case None       => rendered += lines(lineNo - 1)
            }
        }
        rendered.mkString("\n")
    }

    /**
     *  Builds copy-ready citation guidance for an inline paginated read.
     *
     *  Scratch-reference bodies and unpaginated conversions expose no visible page
     *  anchors, so they deliberately receive no `cite_as` template.
     */
    private def citationGuidance(output: FilesReadOutput, inlineBody: Boolean): List[(String, String)] =
    {
        if (!inlineBody || output.displayContent.isEmpty) Nil
        else output.citationPath.toList.flatMap { canonical =>
            List(
                "cite_as"   -> s"($canonical, page N)",
                "cite_note" -> "cite the original document, not the .md conversion"
            )
        }
    }

    /**
     *  Converts raw output to a [[ToolResult]], routing large bodies to the scratchpad.
     *  @param output  Raw output from [[execute]].
     *  @param ctx     Runtime execution context for scratchpad storage.
     *  @return        Typed [[ToolResult]] ready for [[agentica.shell.Presentation]].
     */
    def render(output: FilesReadOutput, ctx: ExecutionContext): ToolResult =
    {
        output.error match
        {
            case Some(FilesError.PathEscaped) =>
                ToolResult(status = ToolStatus.Err(
                    code    = FilesError.PathEscaped.toErrorCode,
                    message = s"Path escapes workspace: ${output.sourcePath}",
                    hints   = List("Use a path within the workspace root.")
                ))
            case Some(FilesError.NotFound) =>
                ToolResult(status = ToolStatus.Err(
                    code    = FilesError.NotFound.toErrorCode,
                    message = s"File not found: ${output.sourcePath}",
                    hints   = List("Check the path is correct and within the workspace.")
                ))
            case Some(FilesError.IoError(msg)) =>
                ToolResult(status = ToolStatus.Err(code = ErrorCode.InternalError, message = msg))
            case Some(error) =>
                ToolResult(status = ToolStatus.Err(code = error.toErrorCode, message = s"File read failed: ${error.toErrorCode.value}"))
            case None =>
                val rangeNote      = if (output.truncated) " · partial" else ""
                val visibleContent = output.displayContent.getOrElse(output.content)
                val citationMeta   = output.citationPath.map("citation_source" -> _).toList
                if (!output.truncated)
                {
                    // Full file read: always store path-keyed; return inline + stored: for small,
                    // ScratchRef only for large.
                    val entry = ScratchEntry(
                        content      = output.content,
                        sizeBytes    = output.sizeBytes,
                        lineCount    = output.totalLines,
                        sourcePath   = output.sourcePath,
                        lastModified = output.lastModified,
                        storedAt     = System.currentTimeMillis()
                    )
                    val ref  = ctx.scratchpad.store(output.sourcePath, entry)
                    val body = if (visibleContent.length <= Presentation.BODY_BUDGET_CHARS)
                        ToolBody.Inline(visibleContent)
                    else
                        ToolBody.ScratchRef(
                            ref        = ref,
                            sourcePath = output.citationPath.getOrElse(output.sourcePath),
                            sizeBytes  = output.sizeBytes,
                            lineCount  = output.totalLines
                        )
                    val inlineBody = body.isInstanceOf[ToolBody.Inline]
                    val meta = ListMap(
                        "size"   -> f"${output.sizeBytes / 1024.0}%.1f KB",
                        "lines"  -> s"${output.totalLines}",
                        "stored" -> ref
                    ) ++ citationMeta ++ citationGuidance(output, inlineBody)
                    val fullMeta = body match
                        case ToolBody.Inline(_) =>
                            meta + ("hint" -> "complete file returned — answer from content above before searching")
                        case _ =>
                            meta + ("hint" -> "large file stored — use files_search to locate a section, then files_read lines=a-b to read it")
                    ToolResult(
                        status   = ToolStatus.Ok,
                        metadata = fullMeta,
                        body = Some(body)
                    )
                }
                else
                {
                    // Range (truncated) read: return inline only; don't store partial content.
                    ToolResult(
                        status   = ToolStatus.Ok,
                        metadata = ListMap(
                            "size"  -> f"${output.sizeBytes / 1024.0}%.1f KB",
                            "lines" -> s"${output.totalLines}$rangeNote"
                        ) ++ citationMeta ++ citationGuidance(output, inlineBody = true),
                        body = Some(ToolBody.Inline(visibleContent))
                    )
                }
        }
    }
}
