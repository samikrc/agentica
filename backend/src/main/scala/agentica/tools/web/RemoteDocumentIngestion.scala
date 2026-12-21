package agentica.tools.web

import agentica.agent.AgentEvent
import agentica.doc.{DocumentFormat, DocumentIngestion, DocumentIngestionContext, DocumentIngestionErrorKind, DocumentProvenance, PageAttribution, PageVisionTranscriber}
import agentica.permissions.PermissionTargetKind
import agentica.tools.{ExecutionContext, PermissionTarget, UntrustedContent}
import agentica.workspace.WorkspaceKind

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import scala.util.control.NonFatal

/**
 *  Result of converting one remote document through the shared ingestion pipeline.
 *  @param content       Annotated Markdown content.
 *  @param citationPath  Cached filename used for page citations.
 *  @param pageCount     Page or slide count.
 *  @param conversion    Conversion mode (`vision` or `text-layer`).
 *  @param format        Document format.
 *  @param workspacePath Workspace-relative source path when persisted.
 */
case class RemoteDocumentResult(
    content:       String,
    citationPath:  String,
    pageCount:     Int,
    conversion:    String,
    format:        DocumentFormat,
    workspacePath: Option[String]
)

/**
 *  Detects and ingests remote PDF, DOCX, and PPTX responses.
 */
object RemoteDocumentIngestion
{
    private val DocxMime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    private val PptxMime = "application/vnd.openxmlformats-officedocument.presentationml.presentation"

    /**
     *  Detects a supported document format from a response content type or URL extension.
     *  @param url          Final response URL.
     *  @param contentType  Response media type without parameters.
     *  @return             Detected document format, when supported.
     */
    def detect(url: URI, contentType: String): Option[DocumentFormat] =
    {
        val mediaType = Option(contentType).getOrElse("").split(";").headOption.getOrElse("").trim.toLowerCase
        mediaType match
        {
            case "application/pdf" => Some(DocumentFormat.PDF)
            case value if value == DocxMime => Some(DocumentFormat.DOCX)
            case value if value == PptxMime => Some(DocumentFormat.PPTX)
            case "application/octet-stream" => formatFromUrl(url)
            case _ => formatFromUrl(url)
        }
    }

    /**
     *  Reports whether a URL path ends with a supported document extension.
     *  @param url     Candidate URL.
     *  @param format  Optional expected format.
     *  @return        `true` when the URL names a supported document.
     */
    def hasDocumentExtension(url: URI, format: Option[DocumentFormat] = None): Boolean =
    {
        val detected = formatFromUrl(url)
        format match
        {
            case Some(expected) => detected.contains(expected)
            case None           => detected.nonEmpty
        }
    }

    /**
     *  Returns the workspace downloads permission target for a document URL.
     *  @param url  Final response URL.
     *  @param ctx  Runtime execution context.
     *  @return     `downloads` permission target when the URL names a document and a workspace exists.
     */
    def workspacePermissionTarget(url: URI, ctx: ExecutionContext): Option[PermissionTarget] =
        if (ctx.session.rootPath.nonEmpty &&
            !WorkspaceKind.isEphemeral(ctx.session.workspaceKind) &&
            hasDocumentExtension(url)) {
            Some(PermissionTarget(
                grantKey      = "downloads",
                displayPath   = Some("downloads"),
                defaultPrefix = Some("downloads"),
                kind          = PermissionTargetKind.Download,
                fullURL       = Some(url.toString)
            ))
        }
        else None

    /**
     *  Ingests a remote document into workspace downloads or an ephemeral directory.
     *  @param response  Bounded HTTP response.
     *  @param format    Detected document format.
     *  @param ctx       Runtime execution context.
     *  @return          Annotated document result or a safe failure.
     */
    def ingest(
        response: WebFetchResponse,
        format: DocumentFormat,
        ctx: ExecutionContext
    ): Either[WebFetchFailure, RemoteDocumentResult] =
    {
        val filename = safeFilename(response.finalUrl, format)
        val hasDownloadsGrant =
            try ctx.permissions.scopeStore.hasGrant(ctx.session.id, "web_fetch", "downloads")
            catch case NonFatal(_) => false
        val ephemeralSession = WorkspaceKind.isEphemeral(ctx.session.workspaceKind)
        val workspace = ctx.session.rootPath.flatMap { root =>
            if (ephemeralSession) {
                Some(Paths.get(root).resolve("downloads"))
            }
            else if (hasDocumentExtension(response.finalUrl, Some(format)) && hasDownloadsGrant) {
                Some(Paths.get(root).resolve("downloads"))
            }
            else None
        }
        val ephemeral = workspace.isEmpty
        val targetDir =
            try workspace.getOrElse(Files.createTempDirectory("agentica-web-doc"))
            catch
            {
                case NonFatal(error) =>
                    return Left(WebFetchFailure(s"Could not create temporary document directory: ${error.getMessage}"))
            }
        try
        {
            Files.createDirectories(targetDir)
            val sourcePath = uniquePath(targetDir.resolve(filename), response.body)
            if (!Files.exists(sourcePath) || !java.util.Arrays.equals(Files.readAllBytes(sourcePath), response.body)) {
                Files.write(sourcePath, response.body)
            }
            val markdownPath = markdownSibling(sourcePath)
            val cachedMarkdown =
                if (!ephemeral && isFreshMarkdown(sourcePath, markdownPath)) Some(Files.readString(markdownPath))
                else None
            val result = cachedMarkdown match
            {
                case Some(markdown) =>
                    Right((
                        markdown,
                        PageVisionTranscriber.pageCount(markdown),
                        "cached"
                    ))
                case None =>
                    val debugDir =
                        if (ctx.runtimeSettings.document.debugMode) Some(targetDir.resolve("debug"))
                        else None
                    DocumentIngestion.transcribe(
                        path                 = sourcePath,
                        format               = format,
                        enrichImages         = true,
                        allowPDFTextFallback = ctx.runtimeSettings.webFetch.allowPDFTextFallback,
                        context              = DocumentIngestionContext(
                            toolName        = "web_fetch",
                            llmProvider     = ctx.models.llm,
                            vlmProvider     = ctx.models.vlm,
                            traceId         = ctx.traceId,
                            sessionId       = ctx.session.id,
                            parallelism     = ctx.runtimeSettings.document.vlmParallelism,
                            debugImageDir   = debugDir,
                            debugStem       = stem(sourcePath.getFileName.toString),
                            tokenAccounting = ctx.tokenAccounting,
                            onProgress      = (cur, total) =>
                                ctx.onEvent(AgentEvent.ToolProgress(
                                    "web_fetch",
                                    s"Transcribing ${unitName(format)} $cur / $total",
                                    cur,
                                    total
                                ))
                        )
                    ).map(document => (document.markdown, document.pageCount, conversionName(document.conversion)))
            }
            result match
            {
                case Left(error) =>
                    if (ephemeral) deleteRecursively(targetDir)
                    Left(WebFetchFailure(errorMessage(error.kind, error.message)))
                case Right((markdown, pageCount, conversion)) =>
                    if (cachedMarkdown.isEmpty) Files.writeString(markdownPath, markdown, StandardCharsets.UTF_8)
                    DocumentProvenance.markUntrusted(markdownPath, response.finalUrl.toString)
                    val workspacePath =
                        if (ephemeral) None
                        else Some(Paths.get(ctx.session.rootPath.get).toAbsolutePath.normalize()
                            .relativize(sourcePath.toAbsolutePath.normalize()).toString.replace('\\', '/'))
                    val citationPath = workspacePath.getOrElse(filename)
                    val annotated = PageAttribution.annotate(markdown, citationPath).getOrElse(markdown)
                    val content = UntrustedContent.mark(annotated, response.finalUrl.toString)
                    if (workspace.nonEmpty && !ephemeralSession) {
                        ctx.permissions.scopeStore.consumeOnce(ctx.session.id, "web_fetch", "downloads")
                    }
                    if (ephemeral) deleteRecursively(targetDir)
                    Right(RemoteDocumentResult(
                        content       = content,
                        citationPath  = citationPath,
                        pageCount     = pageCount,
                        conversion    = conversion,
                        format        = format,
                        workspacePath = workspacePath
                    ))
            }
        }
        catch
        {
            case NonFatal(error) =>
                if (ephemeral) deleteRecursively(targetDir)
                val message = Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(180)
                Left(WebFetchFailure(s"Remote document ingestion failed: $message"))
        }
    }

    /**
     *  Returns the stable metadata name for a conversion mode.
     *  @param conversion  Conversion mode.
     *  @return            Lower-case hyphenated name.
     */
    private def conversionName(conversion: agentica.doc.DocumentConversion): String =
        conversion match
        {
            case agentica.doc.DocumentConversion.Vision    => "vision"
            case agentica.doc.DocumentConversion.TextLayer => "text-layer"
            case agentica.doc.DocumentConversion.Stub      => "stub"
        }

    /**
     *  Maps an ingestion failure to a user-facing message.
     *  @param kind     Failure category.
     *  @param message  Underlying diagnostic.
     *  @return         Safe message.
     */
    private def errorMessage(kind: DocumentIngestionErrorKind, message: String): String =
        kind match
        {
            case DocumentIngestionErrorKind.VisionUnavailable =>
                message + " Enable PDF text fallback for PDFs if a lower-fidelity text layer is acceptable."
            case _ => message
        }

    /**
     *  Extracts a supported format from the URL path extension.
     *  @param url  Candidate URL.
     *  @return     Detected format, when present.
     */
    private def formatFromUrl(url: URI): Option[DocumentFormat] =
    {
        val path = Option(url.getPath).getOrElse("").toLowerCase
        if (path.endsWith(".pdf")) Some(DocumentFormat.PDF)
        else if (path.endsWith(".docx")) Some(DocumentFormat.DOCX)
        else if (path.endsWith(".pptx")) Some(DocumentFormat.PPTX)
        else None
    }

    /**
     *  Builds a safe local filename from a remote URL.
     *  @param url     Final URL.
     *  @param format  Detected format.
     *  @return        Sanitized filename with the correct extension.
     */
    private def safeFilename(url: URI, format: DocumentFormat): String =
    {
        val extension = format match
        {
            case DocumentFormat.PDF  => ".pdf"
            case DocumentFormat.DOCX => ".docx"
            case DocumentFormat.PPTX => ".pptx"
        }
        val raw = Option(url.getPath).getOrElse("")
            .split('/').lastOption.getOrElse("")
            .replaceAll("[^A-Za-z0-9._-]", "_")
            .trim
        val base = if (raw.isEmpty || raw == "." || raw == "..") s"document$extension" else raw
        if (base.toLowerCase.endsWith(extension)) base
        else if (base.contains('.')) base.substring(0, base.lastIndexOf('.')) + extension
        else base + extension
    }

    /**
     *  Avoids overwriting a different file with the same name.
     *  @param candidate  Preferred path.
     *  @param bytes      Incoming bytes.
     *  @return           Existing identical path or a collision-safe path.
     */
    private def uniquePath(candidate: Path, bytes: Array[Byte]): Path =
    {
        if (!Files.exists(candidate)) candidate
        else if (java.util.Arrays.equals(Files.readAllBytes(candidate), bytes)) candidate
        else
        {
            val name = candidate.getFileName.toString
            val dot  = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val ext  = if (dot > 0) name.substring(dot) else ""
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .map("%02x".format(_)).mkString.take(8)
            candidate.getParent.resolve(s"$stem-$hash$ext")
        }
    }

    /**
     *  Reports whether a Markdown sibling is fresh and usable for its source.
     *  @param source        Source document path.
     *  @param markdownPath  Markdown sibling path.
     *  @return              `true` when the Markdown is non-trivial and not older than the source.
     */
    private def isFreshMarkdown(source: Path, markdownPath: Path): Boolean =
    {
        try
            Files.isRegularFile(markdownPath) &&
                Files.size(markdownPath) > 100 &&
                Files.getLastModifiedTime(markdownPath).toMillis >= Files.getLastModifiedTime(source).toMillis
        catch case NonFatal(_) => false
    }

    /**
     *  Returns the Markdown sibling path for a source document.
     *  @param source  Source document path.
     *  @return        `<stem>.md` beside the source.
     */
    private def markdownSibling(source: Path): Path =
    {
        val name = source.getFileName.toString
        val dot  = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        source.getParent.resolve(stem + ".md")
    }

    /**
     *  Returns a filename stem.
     *  @param name  Filename.
     *  @return      Stem without extension.
     */
    private def stem(name: String): String =
    {
        val dot = name.lastIndexOf('.')
        if (dot > 0) name.substring(0, dot) else name
    }

    /**
     *  Returns the progress noun for a document format.
     *  @param format  Document format.
     *  @return        `page` or `slide`.
     */
    private def unitName(format: DocumentFormat): String =
        if (format == DocumentFormat.PPTX) "slide" else "page"

    /**
     *  Deletes a temporary directory recursively.
     *  @param dir  Directory to remove.
     */
    private def deleteRecursively(dir: Path): Unit =
    {
        if (Files.exists(dir))
        {
            val stream = Files.walk(dir)
            try stream.sorted(java.util.Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
            finally stream.close()
        }
    }
}
