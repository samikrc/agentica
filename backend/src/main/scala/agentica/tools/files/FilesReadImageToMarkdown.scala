package agentica.tools.files

import agentica.agent.AgentEvent
import agentica.doc.{DocumentFormat, DocumentIngestion, DocumentIngestionContext, DocumentIngestionErrorKind, DocumentProvenance, ImageConversionCache, ImageConversionMetadata, ImageNormalizer, ImageTranscription, PageVisionTranscriber}
import agentica.observability.TraceLogger
import agentica.shell.PathSandbox
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ErrorCode, ExecutionContext, FilesError, PermissionTarget, Tool, ToolBody, ToolResult, ToolStatus}
import agentica.util.SecureFiles
import java.nio.file.{Files, Path, Paths}
import java.nio.file.attribute.BasicFileAttributes
import scala.collection.immutable.ListMap
import scala.util.control.NonFatal

/**
 *  Validated input for [[FilesReadImageToMarkdown]].
 *  @param path       Relative path to the image file within the workspace.
 *  @param imageType  Requested image type (`auto` or an explicit type).
 */
case class FilesReadImageToMarkdownInput(path: java.nio.file.Path, imageType: String)

/**
 *  Raw output of [[FilesReadImageToMarkdown.execute]].
 *  @param markdownPath   Path to the generated/cached Markdown sidecar.
 *  @param pageCount      Number of provenance-bearing pages; always 1 for a successful image conversion.
 *  @param sizeBytes      Source image size in bytes.
 *  @param sourcePath     Workspace-relative source path.
 *  @param wasRegenerated Whether Markdown was freshly generated rather than cache-reused.
 *  @param detectedType   Effective image type used for transcription.
 *  @param maxDimension   Longest-side pixel cap used for transcription.
 *  @param error          None on success; Some(error) on failure.
 */
case class FilesReadImageToMarkdownOutput(
    markdownPath:   String,
    pageCount:      Int,
    sizeBytes:      Long,
    sourcePath:     String,
    wasRegenerated: Boolean,
    detectedType:   String,
    maxDimension:   Int,
    error:          Option[FilesError] = None
)

/**
 *  Implements `files_read_image_to_markdown` — converts one workspace image to
 *  cached Markdown through type-aware Vision LLM ingestion.
 *
 *  The tool writes `<stem>.md` beside the image and a hidden metadata sidecar
 *  tying the cache to source mtime, vision model, prompt hash, requested type,
 *  detected type, and maximum image dimension. Parent-directory permission is
 *  enforced by [[agentica.permissions.PermissionMiddleware]] before dispatch.
 */
object FilesReadImageToMarkdown extends Tool[FilesReadImageToMarkdownInput, FilesReadImageToMarkdownOutput]
{
    val name: String = "files_read_image_to_markdown"

    val schema: CommandSchema = CommandSchema(
        fullName = name,
        summary  = "Convert an image of handwritten, printed, newspaper, or mixed content to Markdown using a Vision LLM",
        args     = List(
            ArgSpec("path",       "Relative path to the image file (png, jpg, jpeg, webp, gif, bmp, tif, tiff)", required = true),
            ArgSpec("image_type", "Image type: auto, handwritten, printed, newspaper, or mixed (default: auto)", required = false, default = Some("auto"))
        ),
        example  = """files_read_image_to_markdown path="notes.jpg" image_type=handwritten"""
    )

    /**
     *  Validates image-to-Markdown arguments.
     *  @param args  Raw native-call arguments.
     *  @return      Validated input or an [[ArgError]].
     */
    def validate(args: Map[String, String]): Either[ArgError, FilesReadImageToMarkdownInput] =
    {
        args.get("path") match
        {
            case None =>
                Left(ArgError("Missing required argument: path", Some("path")))
            case Some(rawPath) if !ImageNormalizer.hasImageExtension(rawPath) =>
                val mdPath = if (rawPath.toLowerCase.endsWith(".md")) rawPath else rawPath + ".md"
                Left(ArgError(
                    message = s"files_read_image_to_markdown only accepts image files; '$rawPath' is not a supported image",
                    arg     = Some("path"),
                    hints   = List(
                        "Supported extensions: png, jpg, jpeg, webp, gif, bmp, tif, tiff.",
                        "Use files_read to read an already-converted Markdown file."
                    ),
                    trySuggestions = List(s"""files_read path=\"$mdPath\"""")
                ))
            case Some(rawPath) =>
                val requested = args.getOrElse("image_type", ImageTranscription.AutoType).trim.toLowerCase(java.util.Locale.ROOT)
                if (requested != ImageTranscription.AutoType && !ImageTranscription.ExplicitTypes.contains(requested))
                {
                    Left(ArgError(
                        "image_type must be one of: auto, handwritten, printed, newspaper, mixed",
                        Some("image_type")
                    ))
                }
                else Right(FilesReadImageToMarkdownInput(Paths.get(rawPath), requested))
        }
    }

    /**
     *  Converts a workspace image into cached Markdown using the configured vision provider.
     *  @param input  Validated conversion input.
     *  @param ctx    Execution context providing workspace, permissions, and providers.
     *  @return       Raw conversion output including cache and error metadata.
     */
    def execute(input: FilesReadImageToMarkdownInput, ctx: ExecutionContext): FilesReadImageToMarkdownOutput =
    {
        val rootStr = ctx.session.rootPath.getOrElse("")
        PathSandbox.resolve(rootStr, input.path.toString) match
        {
            case Left(_) =>
                emptyOutput(input.path.toString, Some(FilesError.PathEscaped))
            case Right(resolved) =>
                val sourcePath = PathSandbox.canonicalRoot(rootStr)
                    .relativize(resolved).toString
                readImage(input, ctx, resolved, sourcePath)
        }
    }

    /**
     *  Declares the parent-directory write target for the permission middleware.
     *  The target is omitted when the call cannot reach the write — missing or
     *  oversized source, no vision provider, or an already valid cache.
     *
     *  @param input  Validated conversion input.
     *  @param ctx    Runtime execution context.
     *  @return       Grant target when the call will write the `.md` cache file.
     */
    override def permissionTarget(input: FilesReadImageToMarkdownInput, ctx: ExecutionContext): Option[PermissionTarget] =
        try
        {
            val rootStr = ctx.session.rootPath.getOrElse("")
            PathSandbox.resolve(rootStr, input.path.toString).toOption
                .filter(path => Files.isRegularFile(path))
                .flatMap { resolved =>
                    val model = DocumentIngestion.visionModelFor(ctx.models.llm, ctx.models.vlm)
                    val markdownPath = DocumentProvenance.markdownSiblingFor(resolved)
                    val cacheValid = (model, markdownPath) match
                    {
                        case (Some(modelName), Some(markdown)) =>
                            ImageConversionCache.valid(markdown, resolved, input.imageType, modelName).nonEmpty
                        case _ => false
                    }
                    val tooLarge = Files.size(resolved) > ImageNormalizer.MaxImageBytes
                    val workspaceRoot = Paths.get(rootStr)
                    val unsafeDestination = markdownPath.exists { markdown =>
                        try
                        {
                            SecureFiles.validateWritableWithin(workspaceRoot, markdown)
                            SecureFiles.validateWritableWithin(workspaceRoot, ImageConversionCache.metadataPath(markdown))
                            false
                        }
                        catch { case NonFatal(_) => true }
                    }
                    if (cacheValid || model.isEmpty || tooLarge || unsafeDestination) None
                    else
                    {
                        val parentRelPath = PathSandbox.canonicalRoot(rootStr)
                            .relativize(resolved.getParent).toString
                        val dirKey = if (parentRelPath.isEmpty) "." else parentRelPath
                        Some(PermissionTarget(grantKey = dirKey, displayPath = Some(dirKey)))
                    }
                }
        }
        catch
        {
            case NonFatal(error) =>
                TraceLogger.warn(ctx.traceId, "image_permission_target_inspection",
                    Map("path" -> input.path.toString, "error" -> String.valueOf(error.getMessage)))
                None
        }

    /**
     *  Performs cache validation, normalization/classification/transcription,
     *  Markdown persistence, and cache-metadata persistence.
     *
     *  @param input       Validated conversion options.
     *  @param ctx         Execution context providing permissions and model providers.
     *  @param resolved    Sandbox-validated absolute source path.
     *  @param sourcePath  Workspace-relative source path used in results.
     *  @return            Raw image conversion output.
     */
    private def readImage(
        input:      FilesReadImageToMarkdownInput,
        ctx:        ExecutionContext,
        resolved:   Path,
        sourcePath: String
    ): FilesReadImageToMarkdownOutput =
    {
        try
        {
            if (!Files.exists(resolved) || !Files.isRegularFile(resolved))
            {
                return emptyOutput(sourcePath, Some(FilesError.NotFound))
            }

            val sizeBytes   = Files.size(resolved)
            val sourceAttrs = Files.readAttributes(resolved, classOf[BasicFileAttributes])
            val sourceMtime = sourceAttrs.lastModifiedTime().toMillis
            if (sizeBytes > ImageNormalizer.MaxImageBytes)
            {
                return emptyOutput(
                    sourcePath,
                    Some(FilesError.IoError(s"Image exceeds the ${ImageNormalizer.MaxImageBytes / (1024 * 1024)} MB size limit")),
                    sizeBytes
                )
            }

            val markdownPath = DocumentProvenance.markdownSiblingFor(resolved).getOrElse(
                resolved.getParent.resolve(resolved.getFileName.toString + ".md")
            )
            val markdownRelPath = PathSandbox.canonicalRoot(ctx.session.rootPath.getOrElse(""))
                .relativize(markdownPath).toString
            val selectedModel = DocumentIngestion.visionModelFor(ctx.models.llm, ctx.models.vlm)

            val cachedMetadata = selectedModel.flatMap { model =>
                ImageConversionCache.valid(markdownPath, resolved, input.imageType, model)
            }
            cachedMetadata match
            {
                case Some(metadata) =>
                    return FilesReadImageToMarkdownOutput(
                        markdownPath   = markdownRelPath,
                        pageCount      = 1,
                        sizeBytes      = sizeBytes,
                        sourcePath     = sourcePath,
                        wasRegenerated = false,
                        detectedType   = metadata.detectedType,
                        maxDimension   = metadata.maxDimension
                    )
                case None => ()
            }

            val workspaceRoot = Paths.get(ctx.session.rootPath.getOrElse(""))
            try
            {
                SecureFiles.validateWritableWithin(workspaceRoot, markdownPath)
                SecureFiles.validateWritableWithin(workspaceRoot, ImageConversionCache.metadataPath(markdownPath))
            }
            catch
            {
                case NonFatal(error) =>
                    return emptyOutput(
                        sourcePath,
                        Some(FilesError.IoError(s"Unsafe image conversion output: ${error.getMessage}")),
                        sizeBytes
                    )
            }

            TraceLogger.info(ctx.traceId, "files_read_image_to_markdown_transcribe",
                Map("path" -> resolved.toString, "image_type" -> input.imageType))
            val debugDir = if (ctx.runtimeSettings.document.debugMode) Some(resolved.getParent.resolve("debug")) else None
            val ingestion = DocumentIngestion.transcribe(
                path                 = resolved,
                format               = DocumentFormat.IMAGE,
                enrichImages         = true,
                allowPDFTextFallback = false,
                context              = DocumentIngestionContext(
                    toolName        = name,
                    llmProvider     = ctx.models.llm,
                    vlmProvider     = ctx.models.vlm,
                    traceId         = ctx.traceId,
                    sessionId       = ctx.session.id,
                    parallelism     = 1,
                    debugImageDir   = debugDir,
                    debugStem       = stem(resolved.getFileName.toString),
                    tokenAccounting = ctx.tokenAccounting,
                    onProgress      = (cur, total) =>
                        ctx.onEvent(AgentEvent.ToolProgress(name, s"Transcribing image $cur / $total", cur, total))
                ),
                imageType = input.imageType
            )
            val document = ingestion match
            {
                case Left(error) =>
                    val message = error.kind match
                    {
                        case DocumentIngestionErrorKind.VisionUnavailable =>
                            "Vision LLM required for image transcription. Configure a multimodal provider " +
                                "in Settings → VLM tab, or ensure the primary LLM supports vision."
                        case _ => s"Image conversion failed: ${error.message}"
                    }
                    return emptyOutput(sourcePath, Some(FilesError.IoError(message)), sizeBytes)
                case Right(value) => value
            }

            try
            {
                val metadata = ImageConversionMetadata(
                    schemaVersion = ImageConversionCache.SchemaVersion,
                    sourceMtime    = sourceMtime,
                    visionModel    = document.visionModel.orElse(selectedModel).getOrElse(""),
                    promptHash     = document.promptHash.getOrElse(
                        ImageTranscription.promptHashFor(input.imageType, document.imageType.getOrElse("unknown"))
                    ),
                    requestedType  = input.imageType,
                    detectedType   = document.imageType.getOrElse("unknown"),
                    maxDimension   = document.maxDimension.getOrElse(
                        ImageTranscription.imageDimensionFor(document.imageType.getOrElse("unknown"))
                    )
                )
                ImageConversionCache.writeConversion(
                    markdownPath,
                    document.markdown,
                    metadata,
                    Paths.get(ctx.session.rootPath.getOrElse(""))
                )
            }
            catch
            {
                case NonFatal(error) =>
                    TraceLogger.error(ctx.traceId, "files_read_image_to_markdown_write_error",
                        Map("path" -> markdownPath.toString, "error" -> error.getMessage))
                    return emptyOutput(
                        sourcePath,
                        Some(FilesError.IoError(s"Failed to write Markdown cache: ${error.getMessage}")),
                        sizeBytes
                    )
            }

            val grantDir = Option(Paths.get(markdownRelPath).getParent).map(_.toString).getOrElse(".")
            ctx.permissions.scopeStore.consumeOnce(ctx.session.id, name, grantDir)

            FilesReadImageToMarkdownOutput(
                markdownPath   = markdownRelPath,
                pageCount      = document.pageCount,
                sizeBytes      = sizeBytes,
                sourcePath     = sourcePath,
                wasRegenerated = true,
                detectedType   = document.imageType.getOrElse("unknown"),
                maxDimension   = document.maxDimension.getOrElse(0)
            )
        }
        catch
        {
            case NonFatal(error) =>
                val message = Option(error.getMessage).getOrElse(error.getClass.getName)
                TraceLogger.error(ctx.traceId, "files_read_image_to_markdown_error",
                    Map("error" -> message, "detail" -> TraceLogger.throwableSummary(error)))
                emptyOutput(sourcePath, Some(FilesError.IoError(message)))
        }
    }

    /**
     *  Converts image conversion output into the standard tool-result envelope.
     *  @param output  Raw image conversion output.
     *  @param ctx     Execution context for the current run.
     *  @return        Render-ready conversion result or structured error.
     */
    def render(output: FilesReadImageToMarkdownOutput, ctx: ExecutionContext): ToolResult =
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
                    hints   = List(
                        "Check the path is correct and within the workspace.",
                        "If the filename contains spaces or hyphens, you MUST quote the value: path=\"My File - Name.jpg\""
                    ),
                    trySuggestions = List(
                        s"""files_read_image_to_markdown path=\\"${output.sourcePath}\\"""",
                        "files_list"
                    )
                ))
            case Some(FilesError.IoError(message)) =>
                ToolResult(status = ToolStatus.Err(
                    code    = ErrorCode.InternalError,
                    message = message,
                    hints   = List("For image conversion, ensure the file is a readable image and a Vision LLM is configured.")
                ))
            case Some(error) =>
                ToolResult(status = ToolStatus.Err(
                    code    = error.toErrorCode,
                    message = s"Image conversion failed: ${error.toErrorCode.value}"
                ))
            case None =>
                val cacheStatus = if (output.wasRegenerated) "generated" else "cached"
                ToolResult(
                    status   = ToolStatus.Ok,
                    metadata = ListMap(
                        "markdown_path" -> output.markdownPath,
                        "detected_type" -> output.detectedType,
                        "max_dimension" -> output.maxDimension.toString,
                        "pages"         -> output.pageCount.toString,
                        "size"          -> f"${output.sizeBytes / 1024.0}%.1f KB",
                        "cache_status"  -> cacheStatus
                    ),
                    body = Some(ToolBody.Inline(
                        s"Image converted to Markdown: ${output.markdownPath}\n" +
                            s"($cacheStatus, type=${output.detectedType}, max_dimension=${output.maxDimension}, " +
                            f"${output.sizeBytes / 1024.0}%.1f KB)\n" +
                            s"To read the content, use files_read path=\"${output.markdownPath}\" — not the original image path."
                    ))
                )
        }
    }

    /**
     *  Builds an empty failed output while preserving source size when known.
     *  @param sourcePath  Workspace-relative source path.
     *  @param error       Failure to carry.
     *  @param sizeBytes   Source size in bytes when known.
     *  @return            Failed raw output.
     */
    private def emptyOutput(
        sourcePath: String,
        error:      Option[FilesError],
        sizeBytes:  Long = 0L
    ): FilesReadImageToMarkdownOutput =
        FilesReadImageToMarkdownOutput("", 0, sizeBytes, sourcePath, false, "", 0, error)

    /**
     *  Returns the filename stem without its final extension.
     *  @param name  Filename.
     *  @return      Stem used for debug image filenames.
     */
    private def stem(name: String): String =
    {
        val dot = name.lastIndexOf('.')
        if (dot > 0) name.substring(0, dot) else name
    }
}
