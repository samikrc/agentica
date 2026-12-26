package agentica.doc

import agentica.llm.LLMProvider
import agentica.observability.{LLMCallUsage, TokenAccounting, TraceLogger}
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper

import java.nio.file.Path
import scala.util.control.NonFatal

/** Supported document formats for the shared ingestion service. */
enum DocumentFormat
{
    case PDF, DOCX, PPTX, IMAGE
}

/** How the Markdown was produced. */
enum DocumentConversion
{
    case Vision, TextLayer, Stub
}

/**
 *  One converted document produced by [[DocumentIngestion]].
 *  @param markdown    Canonical paginated Markdown.
 *  @param pageCount   Number of pages or slides.
 *  @param format      Source document format.
 *  @param conversion  Conversion path used to produce the Markdown.
 *  @param visionModel  Vision model name, when vision transcription ran.
 *  @param imageType    Effective image type for single-image transcription.
 *  @param maxDimension Longest-side pixel cap for single-image transcription.
 *  @param promptHash   Prompt cache-key hash for single-image transcription.
 */
case class IngestedDocument(
    markdown:     String,
    pageCount:    Int,
    format:       DocumentFormat,
    conversion:   DocumentConversion,
    visionModel:  Option[String],
    imageType:    Option[String] = None,
    maxDimension: Option[Int]    = None,
    promptHash:   Option[String] = None
)

/** Coarse ingestion failure categories. */
enum DocumentIngestionErrorKind
{
    case UnsupportedFormat
    case ConverterUnavailable
    case VisionUnavailable
    case RenderFailed
    case TranscriptionFailed
    case TextLayerFailed
}

/**
 *  Classified ingestion failure safe to surface through a tool.
 *  @param kind     Failure category.
 *  @param message  Human-readable diagnostic.
 */
case class DocumentIngestionError(kind: DocumentIngestionErrorKind, message: String)

/**
 *  Runtime collaborators needed by [[DocumentIngestion]] without coupling the
 *  document package to the tool execution context.
 *  @param toolName         Canonical tool name used for token attribution and logging.
 *  @param llmProvider      Primary model provider.
 *  @param vlmProvider      Optional configured vision-provider candidate.
 *  @param traceId          Trace identifier.
 *  @param sessionId        Session identifier for token accounting.
 *  @param parallelism      Concurrent page transcription count.
 *  @param debugImageDir    Optional directory for rendered page images.
 *  @param debugStem        Filename stem for debug images.
 *  @param tokenAccounting  Optional usage sink.
 *  @param onProgress       Page-progress callback.
 */
case class DocumentIngestionContext(
    toolName:        String,
    llmProvider:     LLMProvider,
    vlmProvider:     Option[LLMProvider],
    traceId:         String,
    sessionId:       String,
    parallelism:     Int,
    debugImageDir:   Option[Path],
    debugStem:       String,
    tokenAccounting: Option[TokenAccounting],
    onProgress:      (Int, Int) => Unit = (_, _) => ()
)

/**
 *  Shared Vision-First document ingestion used by file conversion tools and
 *  remote web-document fetching.
 *
 *  Provider degradation is capability-based:
 *  configured VLM if it supports vision, then the primary LLM if it supports
 *  vision, then the PDF text-layer fallback when enabled.
 */
object DocumentIngestion
{
    /**
     *  Detects a supported document format from a path extension.
     *  @param path  Document path.
     *  @return      Detected format, when supported.
     */
    def formatFor(path: Path): Option[DocumentFormat] =
    {
        val name = path.getFileName.toString.toLowerCase(java.util.Locale.ROOT)
        if (name.endsWith(".pdf")) Some(DocumentFormat.PDF)
        else if (name.endsWith(".docx")) Some(DocumentFormat.DOCX)
        else if (name.endsWith(".pptx")) Some(DocumentFormat.PPTX)
        else if (ImageNormalizer.hasImageExtension(name)) Some(DocumentFormat.IMAGE)
        else None
    }

    /**
     *  Transcribes one document to canonical paginated Markdown.
     *  @param path                  Absolute source document path.
     *  @param format                Source format.
     *  @param enrichImages          Whether to run vision transcription; false produces stub Markdown.
     *  @param allowPDFTextFallback  Whether PDF may use the PDFBox text-layer fallback.
     *  @param context               Runtime collaborators.
     *  @param imageType             Requested image type for `DocumentFormat.IMAGE` (`auto` by default).
     *  @return                      Converted document or a classified failure.
     */
    def transcribe(
        path: Path,
        format: DocumentFormat,
        enrichImages: Boolean,
        allowPDFTextFallback: Boolean,
        context: DocumentIngestionContext,
        imageType: String = "auto"
    ): Either[DocumentIngestionError, IngestedDocument] =
    {
        if (format == DocumentFormat.IMAGE) transcribeImage(path, enrichImages, context, imageType)
        else
        {
        val renderer: PageRenderer = format match
        {
            case DocumentFormat.PDF  => PDFPageRenderer
            case DocumentFormat.DOCX => DOCXPageRenderer
            case DocumentFormat.PPTX => PPTXSlideRenderer
        }
        try
        {
            if (!enrichImages)
            {
                val pageCount = format match
                {
                    case DocumentFormat.DOCX => DOCXPageRenderer.renderToImages(path).size
                    case _                   => renderer.pageCount(path)
                }
                return Right(IngestedDocument(
                    markdown    = PageVisionTranscriber.stubMarkdown(pageCount),
                    pageCount   = pageCount,
                    format      = format,
                    conversion  = DocumentConversion.Stub,
                    visionModel = None
                ))
            }

            resolveVisionProvider(context) match
            {
                case Some(visionProvider) =>
                    val (pageCount, renderBatch) = format match
                    {
                        case DocumentFormat.DOCX =>
                            val images = DOCXPageRenderer.renderToImages(path)
                                .map(PDFPageRenderer.resizeToMaxDimension(_, PDFPageRenderer.MaxImageDimension))
                            (images.size, (from: Int, to: Int) => images.slice(from, to))
                        case _ =>
                            val count = renderer.pageCount(path)
                            (count, (from: Int, to: Int) =>
                                renderer.renderBatch(path, from, to)
                                    .map(PDFPageRenderer.resizeToMaxDimension(_, PDFPageRenderer.MaxImageDimension)))
                    }
                    TraceLogger.info(context.traceId, "document_ingestion_vision_provider",
                        Map(
                            "tool"  -> context.toolName,
                            "model" -> visionProvider.modelName,
                            "pages" -> pageCount.toString
                        ))
                    val markdown = PageVisionTranscriber.transcribe(
                        totalPages    = pageCount,
                        renderBatch   = renderBatch,
                        llmProvider   = visionProvider,
                        traceId       = context.traceId,
                        parallelism   = context.parallelism,
                        debugImageDir = context.debugImageDir,
                        debugStem     = context.debugStem,
                        onProgress    = context.onProgress,
                        onPageResult  = (page, result) => context.tokenAccounting.foreach(_.record(
                            context.traceId,
                            context.sessionId,
                            LLMCallUsage.vision(context.toolName, visionProvider.modelName, page, result)
                        ))
                    )
                    Right(IngestedDocument(
                        markdown    = markdown,
                        pageCount   = pageCount,
                        format      = format,
                        conversion  = DocumentConversion.Vision,
                        visionModel = Some(visionProvider.modelName)
                    ))
                case None if format == DocumentFormat.PDF && allowPDFTextFallback =>
                    val pageCount = PDFPageRenderer.pageCount(path)
                    pdfTextLayer(path, pageCount).map { markdown =>
                        IngestedDocument(
                            markdown    = markdown,
                            pageCount   = pageCount,
                            format      = format,
                            conversion  = DocumentConversion.TextLayer,
                            visionModel = None
                        )
                    }
                case None =>
                    Left(DocumentIngestionError(
                        DocumentIngestionErrorKind.VisionUnavailable,
                        s"Vision-capable provider required for ${format.toString.toUpperCase} ingestion. " +
                            "Configure a VLM or ensure the primary LLM supports vision."
                    ))
            }
        }
        catch
        {
            case NonFatal(error) =>
                val message = Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(240)
                Left(DocumentIngestionError(DocumentIngestionErrorKind.RenderFailed, message))
        }
        }
    }

    /**
     *  Returns the model name that would be selected for vision transcription.
     *  @param llmProvider  Primary model provider.
     *  @param vlmProvider  Optional configured vision-provider candidate.
     *  @return             Selected vision model name, when either provider supports vision.
     */
    def visionModelFor(llmProvider: LLMProvider, vlmProvider: Option[LLMProvider]): Option[String] =
        vlmProvider.filter(_.supportsVision)
            .orElse(Option(llmProvider).filter(_.supportsVision))
            .map(_.modelName)

    /**
     *  Transcribes one source image through the type-aware single-image pipeline.
     *  @param path          Absolute source-image path.
     *  @param enrichImages  Whether vision transcription is requested.
     *  @param context       Runtime collaborators.
     *  @param imageType     Requested image type (`auto` or explicit).
     *  @return              Converted single-page document or classified failure.
     */
    private def transcribeImage(
        path: Path,
        enrichImages: Boolean,
        context: DocumentIngestionContext,
        imageType: String
    ): Either[DocumentIngestionError, IngestedDocument] =
    {
        try
        {
            if (!enrichImages)
            {
                Left(DocumentIngestionError(
                    DocumentIngestionErrorKind.UnsupportedFormat,
                    "Image ingestion does not support enrich_images=false because images have no text layer"
                ))
            }
            else
            {
                resolveVisionProvider(context) match
                {
                    case Some(visionProvider) =>
                        ImageTranscription.transcribe(path, imageType, visionProvider, context).map { result =>
                            IngestedDocument(
                                markdown     = result.markdown,
                                pageCount    = 1,
                                format       = DocumentFormat.IMAGE,
                                conversion   = DocumentConversion.Vision,
                                visionModel  = Some(result.visionModel),
                                imageType    = Some(result.detectedType),
                                maxDimension = Some(result.maxDimension),
                                promptHash   = Some(result.promptHash)
                            )
                        }
                    case None =>
                        Left(DocumentIngestionError(
                            DocumentIngestionErrorKind.VisionUnavailable,
                            "Vision-capable provider required for IMAGE ingestion. " +
                                "Configure a VLM or ensure the primary LLM supports vision."
                        ))
                }
            }
        }
        catch
        {
            case NonFatal(error) =>
                val message = Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(240)
                Left(DocumentIngestionError(DocumentIngestionErrorKind.RenderFailed, message))
        }
    }

    /**
     *  Selects the first vision-capable provider.
     *  @param context  Ingestion collaborators.
     *  @return         Configured VLM when capable, otherwise a capable primary LLM.
     */
    private def resolveVisionProvider(context: DocumentIngestionContext): Option[LLMProvider] =
        context.vlmProvider.filter(_.supportsVision)
            .orElse(Option(context.llmProvider).filter(_.supportsVision))

    /**
     *  Extracts PDF text page by page and preserves canonical page markers.
     *  @param path       Absolute PDF path.
     *  @param pageCount  Known page count.
     *  @return           Paginated Markdown or a classified failure.
     */
    private def pdfTextLayer(path: Path, pageCount: Int): Either[DocumentIngestionError, String] =
    {
        try
        {
            val document = Loader.loadPDF(path.toFile)
            try
            {
                val pages = (1 to pageCount).toList.map { page =>
                    val stripper = new PDFTextStripper()
                    stripper.setStartPage(page)
                    stripper.setEndPage(page)
                    val text = Option(stripper.getText(document)).getOrElse("").trim
                    if (text.isEmpty) s"[Page $page: no text layer]" else text
                }
                Right(PageVisionTranscriber.joinPages(pages))
            }
            finally document.close()
        }
        catch
        {
            case NonFatal(error) =>
                val message = Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(240)
                Left(DocumentIngestionError(DocumentIngestionErrorKind.TextLayerFailed, message))
        }
    }
}
