package agentica.tools.files

import agentica.agent.AgentEvent
import agentica.doc.{PDFPageRenderer, PPTXSlideRenderer, PageVisionTranscriber}
import agentica.llm.LLMProvider
import agentica.observability.{LLMCallUsage, TraceLogger}
import agentica.shell.{PathSandbox, Presentation}
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ErrorCode, ExecutionContext, FilesError, PermissionTarget, Tool, ToolBody, ToolResult, ToolStatus}
import java.nio.file.{Files, Paths, Path}
import java.nio.file.attribute.BasicFileAttributes
import scala.collection.immutable.ListMap

/**
 *  Validated input for [[FilesReadPPTXToMarkdown]].
 *  @param path           Relative path to the PPTX file within the workspace.
 *  @param enrichImages   If true (default), run PageVisionTranscriber on each slide. If false, return stub Markdown.
 */
case class FilesReadPPTXToMarkdownInput(path: java.nio.file.Path, enrichImages: Boolean)

/**
 *  Raw output of [[FilesReadPPTXToMarkdown.execute]].
 *  @param markdownPath Path to the generated/cached Markdown file (e.g., `slides.md` for `slides.pptx`).
 *  @param slideCount   Number of provenance-bearing slides in the converted Markdown;
 *                        0 when a legacy cache has unknown pagination.
 *  @param sizeBytes    File size in bytes.
 *  @param sourcePath   Relative source path (for metadata).
 *  @param wasRegenerated Whether the Markdown was freshly generated (true) or cached (false).
 *  @param error        None on success; Some(error) on failure.
 */
case class FilesReadPPTXToMarkdownOutput(
    markdownPath:   String,
    slideCount:     Int,
    sizeBytes:      Long,
    sourcePath:     String,
    wasRegenerated: Boolean,
    error:          Option[FilesError] = None
)

/**
 *  Implements `files_read_pptx_to_markdown` — converts PPTX to Markdown via Vision-First ingestion.
 *
 *  Pipeline:
 *  1. Validate path (sandbox check)
 *  2. Check staleness: compare source file mtime vs `<document>.md` mtime
 *  3. If cached `.md` is fresh, return its path
 *  4. Render PPTX slides to PNG images via [[PPTXSlideRenderer]] (Apache POI XSLF)
 *  5. Transcribe each slide via [[PageVisionTranscriber]] using VLM (or primary LLM fallback)
 *  6. Assemble with numbered page markers and write to `<document>.md`
 *  7. Return path to the Markdown file
 *
 *  Supports `enrich_images=false` to skip vision and write stub Markdown.
 *  Parent-directory permission is enforced by
 *  [[agentica.permissions.PermissionMiddleware]] before dispatch.
 */
object FilesReadPPTXToMarkdown extends Tool[FilesReadPPTXToMarkdownInput, FilesReadPPTXToMarkdownOutput]
{
    val name: String = "files_read_pptx_to_markdown"

    val schema: CommandSchema = CommandSchema(
        fullName = name,
        summary  = "Convert a PPTX file to Markdown using Vision LLM, with caching",
        args     = List(
            ArgSpec("path",           "Relative path to the PPTX file", required = true),
            ArgSpec("enrich_images", "Run vision LLM on slides (default: true)", required = false, default = Some("true"))
        ),
        example  = """files_read_pptx_to_markdown path=presentation.pptx"""
    )

    /**
     *  Validates PPTX-to-Markdown arguments.
     *  @param args  Raw native-call arguments.
     *  @return      Validated input or an [[ArgError]].
     */
    def validate(args: Map[String, String]): Either[ArgError, FilesReadPPTXToMarkdownInput] =
    {
        args.get("path") match
        {
            case None =>
                Left(ArgError("Missing required argument: path", Some("path")))
            case Some(rawPath) =>
                val enrichImages = args.getOrElse("enrich_images", "true").toLowerCase match
                {
                    case "false" | "0" | "no" => false
                    case _ => true
                }
                Right(FilesReadPPTXToMarkdownInput(Paths.get(rawPath), enrichImages))
        }
    }

    /**
     *  Converts a PPTX into cached Markdown using slide rendering and vision transcription.
     *  @param input  Validated conversion input.
     *  @param ctx    Execution context providing workspace, permissions, and providers.
     *  @return       Raw conversion output including cache and error metadata.
     */
    def execute(input: FilesReadPPTXToMarkdownInput, ctx: ExecutionContext): FilesReadPPTXToMarkdownOutput =
    {
        val rootStr = ctx.session.rootPath.getOrElse("")
        PathSandbox.resolve(rootStr, input.path.toString) match
        {
            case Left(_) =>
                FilesReadPPTXToMarkdownOutput("", 0, 0, input.path.toString, false, Some(FilesError.PathEscaped))
            case Right(resolved) =>
                val sourcePath = Paths.get(rootStr).toAbsolutePath.normalize()
                    .relativize(resolved).toString
                readPPTX(input, ctx, resolved, sourcePath)
        }
    }

    /**
     *  Declares the parent-directory write target for the permission middleware.
     *  @param input  Validated conversion input.
     *  @param ctx    Runtime execution context.
     *  @return       Grant target when the call will write the `.md` cache file.
     */
    override def permissionTarget(input: FilesReadPPTXToMarkdownInput, ctx: ExecutionContext): Option[PermissionTarget] =
        PermissionTargets.directoryTarget(input.path.toString, input.enrichImages, ".pptx", ctx)

    /**
     *  Performs cache validation, rendering, transcription, and cache persistence.
     *  @param input       Validated conversion options.
     *  @param ctx         Execution context providing permissions and model providers.
     *  @param resolved    Sandbox-validated absolute source path.
     *  @param sourcePath  Workspace-relative source path used in results and cache metadata.
     *  @return            Raw PPTX conversion output.
     */
    private def readPPTX(
        input:      FilesReadPPTXToMarkdownInput,
        ctx:        ExecutionContext,
        resolved:   Path,
        sourcePath: String
    ): FilesReadPPTXToMarkdownOutput =
    {
        try
        {
            if (!Files.exists(resolved))
            {
                return FilesReadPPTXToMarkdownOutput("", 0, 0, sourcePath, false, Some(FilesError.NotFound))
            }

            val sizeBytes = Files.size(resolved)
            val sourceAttrs = Files.readAttributes(resolved, classOf[BasicFileAttributes])
            val sourceMtime = sourceAttrs.lastModifiedTime().toMillis

            // Determine the Markdown output path: <document>.md (strip .pptx extension)
            val sourceFileName = resolved.getFileName.toString
            val mdFileName = if (sourceFileName.toLowerCase.endsWith(".pptx"))
                sourceFileName.dropRight(5) + ".md"
            else
                sourceFileName + ".md"
            val mdPath = resolved.getParent.resolve(mdFileName)
            val mdRelPath = Paths.get(ctx.session.rootPath.getOrElse("")).toAbsolutePath.normalize()
                .relativize(mdPath).toString

            // Check if cached Markdown is fresh
            val cachedMdFresh = Files.exists(mdPath) &&
            {
                val mdAttrs = Files.readAttributes(mdPath, classOf[BasicFileAttributes])
                val mdMtime = mdAttrs.lastModifiedTime().toMillis
                mdMtime >= sourceMtime && mdAttrs.size() > 100
            }

            if (cachedMdFresh)
            {
                val slideCount = try
                {
                    val content = Files.readString(mdPath)
                    PageVisionTranscriber.pageCount(content)
                }
                catch
                {
                    case _: Throwable => 0
                }
                return FilesReadPPTXToMarkdownOutput(mdRelPath, slideCount, sizeBytes, sourcePath, false)
            }

            // Get the effective vision provider
            val visionProvider = ctx.vlmProvider.getOrElse(ctx.llmProvider)
            TraceLogger.info(ctx.traceId, "files_read_pptx_vision_provider",
                Map("provider" -> (if (ctx.vlmProvider.isDefined) "vlm" else "llm_fallback"),
                    "model" -> visionProvider.modelName))

            if (input.enrichImages && !visionProvider.supportsVision)
            {
                return FilesReadPPTXToMarkdownOutput(
                    "", 0, sizeBytes, sourcePath, false,
                    Some(FilesError.IoError(
                        "Vision LLM required for PPTX ingestion. Configure a multimodal provider in Settings → VLM tab, or ensure the primary LLM supports vision."
                    ))
                )
            }

            TraceLogger.info(ctx.traceId, "files_read_pptx_to_markdown_render", Map("path" -> sourcePath))
            val slideCount = PPTXSlideRenderer.pageCount(resolved)

            val debugDir  = if (ctx.debugMode) Some(resolved.getParent.resolve("debug")) else None
            val debugStem = if (sourceFileName.toLowerCase.endsWith(".pptx")) sourceFileName.dropRight(5) else sourceFileName

            val markdown = if (input.enrichImages)
            {
                PageVisionTranscriber.transcribe(
                    totalPages    = slideCount,
                    renderBatch   = (from, to) => PPTXSlideRenderer.renderBatch(resolved, from, to)
                        .map(PDFPageRenderer.resizeToMaxDimension(_, PDFPageRenderer.MaxImageDimension)),
                    llmProvider   = visionProvider,
                    traceId       = ctx.traceId,
                    parallelism   = ctx.vlmParallelism,
                    debugImageDir = debugDir,
                    debugStem     = debugStem,
                    onProgress    = (cur, total) =>
                        ctx.onEvent(AgentEvent.ToolProgress(name, s"Transcribing slide $cur / $total", cur, total)),
                    onPageResult  = (page, result) => ctx.tokenAccounting.foreach(_.record(
                        ctx.traceId, ctx.session.id,
                        LLMCallUsage.vision(name, visionProvider.modelName, page, result)))
                )
            }
            else
            {
                PageVisionTranscriber.stubMarkdown(slideCount)
            }

            // Write assembled Markdown to file
            try
            {
                Files.writeString(mdPath, markdown)
            }
            catch
            {
                case t: Throwable =>
                    TraceLogger.error(ctx.traceId, "files_read_pptx_to_markdown_write_error",
                        Map("path" -> mdPath.toString, "error" -> t.getMessage))
                    return FilesReadPPTXToMarkdownOutput(
                        "", slideCount, sizeBytes, sourcePath, false,
                        Some(FilesError.IoError(s"Failed to write Markdown file: ${t.getMessage}"))
                    )
            }

            // Consume any `Once`-scoped grant covering the write directory.
            val grantDir = Option(Paths.get(mdRelPath).getParent).map(_.toString).getOrElse(".")
            ctx.scopeStore.consumeOnce(ctx.session.id, name, grantDir)

            FilesReadPPTXToMarkdownOutput(mdRelPath, slideCount, sizeBytes, sourcePath, true)
        }
        catch
        {
            case t: Throwable =>
                val msg = Option(t.getMessage).getOrElse(t.getClass.getName)
                TraceLogger.error(ctx.traceId, "files_read_pptx_to_markdown_error", Map("error" -> msg))

                // Handle corrupted cache
                val mdPath = resolved.getParent.resolve(resolved.getFileName.toString.dropRight(5) + ".md")
                if (Files.exists(mdPath) && msg.contains("markdown"))
                {
                    try
                    {
                        Files.delete(mdPath)
                        TraceLogger.info(ctx.traceId, "files_read_pptx_to_markdown_corrupted_cache_deleted",
                            Map("path" -> mdPath.toString))
                        return FilesReadPPTXToMarkdownOutput(
                            "", 0, 0, sourcePath, false,
                            Some(FilesError.IoError("Cached Markdown file was corrupted and has been deleted. Please retry the conversion."))
                        )
                    }
                    catch { case _: Throwable => }
                }

                FilesReadPPTXToMarkdownOutput("", 0, 0, sourcePath, false, Some(FilesError.IoError(msg)))
        }
    }

    /**
     *  Converts PPTX conversion output into the standard tool-result envelope.
     *  @param output  Raw PPTX conversion output.
     *  @param ctx     Execution context for the current run.
     *  @return        Render-ready conversion result or structured error.
     */
    def render(output: FilesReadPPTXToMarkdownOutput, ctx: ExecutionContext): ToolResult =
    {
        output.error match
        {
            case Some(FilesError.PathEscaped) =>
                ToolResult(status = ToolStatus.Err(
                    code    = ErrorCode.PathEscaped,
                    message = s"Path escapes workspace: ${output.sourcePath}",
                    hints   = List("Use a path within the workspace root.")
                ))
            case Some(FilesError.NotFound) =>
                ToolResult(status = ToolStatus.Err(
                    code    = ErrorCode.NotFound,
                    message = s"File not found: ${output.sourcePath}",
                    hints   = List("Check the path is correct and within the workspace.")
                ))
            case Some(FilesError.IoError(msg)) =>
                ToolResult(status = ToolStatus.Err(
                    code    = ErrorCode.InternalError,
                    message = msg,
                    hints   = List("For PPTX conversion, ensure the file is a valid PPTX and a Vision LLM is configured.")
                ))
            case Some(error) =>
                ToolResult(status = ToolStatus.Err(code = error.toErrorCode, message = s"PPTX conversion failed: ${error.toErrorCode.value}"))
            case None =>
                val cacheStatus = if (output.wasRegenerated) "generated" else "cached"
                val slideCountText = if (output.slideCount > 0) output.slideCount.toString else "unknown"
                ToolResult(
                    status   = ToolStatus.Ok,
                    metadata = ListMap(
                        "markdown_path" -> output.markdownPath,
                        "slides"        -> slideCountText,
                        "size"          -> f"${output.sizeBytes / 1024.0}%.1f KB",
                        "cache_status"  -> cacheStatus
                    ),
                    body = Some(ToolBody.Inline(
                        s"PPTX converted to Markdown: ${output.markdownPath}\n" +
                        s"($cacheStatus, $slideCountText slides, ${f"${output.sizeBytes / 1024.0}%.1f"} KB)\n" +
                        s"To read or search the content, use path=\"${output.markdownPath}\" — not the original .pptx path."
                    ))
                )
        }
    }
}
