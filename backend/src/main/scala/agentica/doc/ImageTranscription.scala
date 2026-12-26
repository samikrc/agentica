package agentica.doc

import agentica.llm.LLMProvider
import agentica.observability.{LLMCallUsage, TraceLogger}
import agentica.util.SecureFiles
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import scala.util.control.NonFatal
import upickle.default.*

/**
 *  Result of one image transcription pipeline run.
 *  @param markdown      Canonical single-page Markdown.
 *  @param detectedType  Effective image type used for prompt and dimension selection.
 *  @param maxDimension  Longest-side pixel cap used for the transcription image.
 *  @param promptHash    Stable hash of the classifier/transcription prompt combination.
 *  @param visionModel   Vision model used for transcription.
 */
case class ImageTranscriptionResult(
    markdown:     String,
    detectedType: String,
    maxDimension: Int,
    promptHash:   String,
    visionModel:  String
)

/**
 *  Sidecar metadata validating an image-to-Markdown cache entry.
 *  @param schemaVersion  Metadata schema version.
 *  @param sourceMtime    Source image modification time in epoch milliseconds.
 *  @param visionModel    Vision model that produced the Markdown.
 *  @param promptHash     Hash of the exact classifier/transcription prompt combination.
 *  @param requestedType  Requested type (`auto` or an explicit type).
 *  @param detectedType   Effective type used for transcription.
 *  @param maxDimension   Longest-side pixel cap used for transcription.
 */
case class ImageConversionMetadata(
    schemaVersion: Int,
    sourceMtime:    Long,
    visionModel:    String,
    promptHash:     String,
    requestedType:  String,
    detectedType:   String,
    maxDimension:   Int
) derives ReadWriter

/**
 *  Image-type-aware vision transcription for single images.
 *
 *  `auto` first classifies a 1200 px normalization with a one-word prompt.
 *  Handwritten, printed, other, and unrecognized classifications reuse that
 *  image; newspaper and mixed classifications re-normalize from the original
 *  bytes at 1600 px so the second pass never upscales an already-resized image.
 *  Explicit types skip classification entirely.
 */
object ImageTranscription
{
    /** Requested type that enables classifier-based detection. */
    val AutoType: String = "auto"

    /** Explicit image types accepted by the workspace tool. */
    val ExplicitTypes: Set[String] = Set("handwritten", "printed", "newspaper", "mixed")

    /** Effective types that may be stored in conversion metadata. */
    val DetectedTypes: Set[String] = ExplicitTypes ++ Set("other", "unknown")

    /** Default longest-side cap for handwriting, printed pages, and adaptive fallback. */
    val DefaultImageDimension: Int = 1200

    /** Longest-side cap for dense newspaper and mixed-page transcription. */
    val DenseImageDimension: Int = 1600

    /** One-word image classifier prompt. */
    val ClassifierPrompt: String =
        """Classify the main content of this image with exactly one lowercase word:
          |handwritten — primarily handwritten notes or handwriting
          |printed — a normal printed document, page, form, slide, sign, or screen
          |newspaper — a newspaper or magazine clipping with multi-column article text
          |mixed — substantial printed text with meaningful handwritten annotations or additions
          |other — none of the above or not enough textual content to classify
          |
          |Answer with one word only: handwritten, printed, newspaper, mixed, or other.""".stripMargin.trim

    /** Handwritten-note transcription prompt. */
    val HandwritingPrompt: String =
        """Transcribe ALL handwritten content visible in this image into Markdown. Preserve the original language and script exactly, including Hindi, Devanagari, Hinglish, or mixed-language text; do not translate or transliterate.
          |
          |Rules:
          |- Transcribe verbatim. Do not correct spelling, grammar, punctuation, capitalization, or incomplete words.
          |- Preserve line breaks, bullets, numbering, indentation, checkboxes, and list structure as closely as possible.
          |- Crossed-out but readable text → Markdown strikethrough: ~~text~~.
          |- Arrows and connectors → Unicode arrows such as → when visually present.
          |- Boxes, underlines, or visually emphasized titles may become headings or bold/italic emphasis only when clearly present.
          |- Sketches, diagrams, and doodles → `[Sketch: short factual description]`; do not invent details.
          |- Illegible words → `[illegible]`; uncertain words must not be guessed.
          |- Dates, times, names, numbers, units, and symbols must be exact.
          |- Do not infer missing words or continue incomplete sentences.
          |- Do not add commentary, explanations, or a title that is not visibly present.
          |
          |Begin the Markdown output immediately with the first visible handwritten content.""".stripMargin.trim

    /** Printed-page transcription prompt adapted from the multi-page document prompt. */
    val PrintedDocumentPrompt: String =
        PageVisionTranscriber.defaultPrompt.replace(
            "This is one page from a multi-page document — it may start mid-sentence, mid-list, or mid-section with no heading at the top. That is normal.",
            "This is a single document image — it may show a complete page, a cropped page region, or a photograph of a printed document."
        )

    /** Newspaper-clipping transcription prompt. */
    val NewspaperPrompt: String =
        """Transcribe the newspaper or magazine clipping in this image into Markdown. Preserve the original language and script exactly, including Hindi, Devanagari, Hinglish, or mixed-language text; do not translate or transliterate.
          |
          |Rules:
          |- Read column by column in natural reading order. Finish one column completely before starting the next; never interleave lines across columns.
          |- Preserve the article hierarchy: headline as #, deck/subheadline as ##, byline/date/edition as plain text immediately after the heading.
          |- Transcribe pull quotes as Markdown blockquotes.
          |- Attach photo captions directly to their photo as `[Photo: caption]`; use `[Photo: no visible caption]` only for meaningful photos without captions.
          |- Skip advertisements, running headers/footers, page furniture, unrelated snippets, and fragments that are clearly not part of the main clipping.
          |- Mark visibly cut-off or cropped text as `[cropped]` at the point where it becomes unreadable.
          |- Preserve "continued on page …" or "continued from page …" notes exactly when visible.
          |- Preserve names, numbers, dates, punctuation, capitalization, and symbols exactly.
          |- Illegible words → `[illegible]`; do not infer missing words.
          |- Meaningful handwritten annotations → `[handwritten: exact annotation]` in place.
          |- Do not add commentary or reconstruct missing columns or continuation pages.
          |
          |Begin the Markdown output immediately with the first visible article content.""".stripMargin.trim

    /** Mixed printed/handwritten transcription prompt. */
    val MixedPrompt: String =
        """Transcribe ALL content visible in this mixed printed-and-handwritten image into Markdown. Preserve the original language and script exactly, including Hindi, Devanagari, Hinglish, or mixed-language text; do not translate or transliterate.
          |
          |Rules:
          |- Transcribe printed text normally, preserving headings, lists, tables, numbers, dates, names, symbols, and line structure.
          |- Mark every meaningful handwritten addition in place as `[handwritten: exact handwritten text]`.
          |- If handwriting annotates or corrects printed text, place the handwritten marker immediately beside the affected printed text without guessing intent.
          |- Preserve handwritten arrows as → and readable crossed-out text as ~~text~~.
          |- Sketches or diagrams → `[Sketch: short factual description]`.
          |- Illegible printed or handwritten words → `[illegible]`; do not infer missing words.
          |- Do not correct spelling or grammar and do not add commentary.
          |
          |Begin the Markdown output immediately with the first visible content.""".stripMargin.trim

    /** Adaptive fallback prompt used when classification is unavailable or returns `other`. */
    val AdaptivePrompt: String =
        """Transcribe ALL meaningful textual and document content visible in this image into Markdown. Preserve the original language and script exactly, including Hindi, Devanagari, Hinglish, or mixed-language text; do not translate or transliterate.
          |
          |Rules:
          |- Determine the visible structure yourself: handwritten note, printed page, newspaper/magazine clipping, mixed document, sign, form, table, or other text-bearing image.
          |- For multi-column layouts, read column by column and never interleave columns.
          |- Transcribe handwriting verbatim without correcting spelling or grammar; mark meaningful handwritten additions in otherwise printed content as `[handwritten: exact text]`.
          |- Preserve line breaks, bullets, numbering, indentation, headings, tables, dates, times, names, numbers, punctuation, and symbols exactly.
          |- Crossed-out readable text → ~~text~~; arrows → →; illegible words → `[illegible]`; cropped text → `[cropped]`.
          |- Photo captions → `[Photo: caption]`; informational diagrams or sketches → `[Sketch: short factual description]`; purely decorative imagery → `[Figure: decorative]`.
          |- Do not infer missing words, translate, transliterate, correct content, or add commentary.
          |- If there is no meaningful text or document content, output only: [No meaningful text]
          |
          |Begin the Markdown output immediately with the first visible content.""".stripMargin.trim

    /**
     *  Normalizes a requested image type. Unknown values fall back to `auto`;
     *  argument validation rejects them before this point for the public tool.
     *  @param requestedType  Raw requested type.
     *  @return               `auto` or one of the supported explicit types.
     */
    def normalizeRequestedType(requestedType: String): String =
    {
        val normalized = Option(requestedType).getOrElse(AutoType).trim.toLowerCase(java.util.Locale.ROOT)
        if (ExplicitTypes.contains(normalized)) normalized else AutoType
    }

    /**
     *  Returns the longest-side pixel cap for an effective image type.
     *  @param imageType  Effective type (`handwritten`, `printed`, `newspaper`, `mixed`, `other`, or `unknown`).
     *  @return           1600 px for newspaper/mixed; otherwise 1200 px.
     */
    def imageDimensionFor(imageType: String): Int =
        imageType match
        {
            case "newspaper" | "mixed" => DenseImageDimension
            case _                     => DefaultImageDimension
        }

    /**
     *  Selects the transcription prompt for an effective image type.
     *  @param imageType  Effective image type.
     *  @return           Type-specific or adaptive transcription prompt.
     */
    def promptFor(imageType: String): String =
        imageType match
        {
            case "handwritten" => HandwritingPrompt
            case "printed"     => PrintedDocumentPrompt
            case "newspaper"   => NewspaperPrompt
            case "mixed"       => MixedPrompt
            case _             => AdaptivePrompt
        }

    /**
     *  Computes the cache-key prompt hash for one requested/effective type pair.
     *  Automatic classification is part of the hash because changing the
     *  classifier prompt can change the selected transcription path.
     *
     *  @param requestedType  `auto` or an explicit requested type.
     *  @param detectedType   Effective image type used for transcription.
     *  @return               Lower-case SHA-256 hex digest.
     */
    def promptHashFor(requestedType: String, detectedType: String): String =
    {
        val material =
            if (requestedType == AutoType) ClassifierPrompt + "\n---\n" + promptFor(detectedType)
            else promptFor(detectedType)
        MessageDigest.getInstance("SHA-256")
            .digest(material.getBytes(StandardCharsets.UTF_8))
            .map("%02x".format(_)).mkString
    }

    /**
     *  Runs image normalization, optional classification, and one vision
     *  transcription call path for a source image.
     *
     *  @param path            Absolute source-image path.
     *  @param requestedType   `auto` or an explicit image type.
     *  @param visionProvider  Vision-capable provider selected by [[DocumentIngestion]].
     *  @param context         Ingestion collaborators used for tracing, progress, debug images, and token accounting.
     *  @return                Transcription result or a classified ingestion failure.
     */
    def transcribe(
        path:           Path,
        requestedType:  String,
        visionProvider: LLMProvider,
        context:        DocumentIngestionContext
    ): Either[DocumentIngestionError, ImageTranscriptionResult] =
    {
        val requested = normalizeRequestedType(requestedType)
        try
        {
            if (Files.size(path) > ImageNormalizer.MaxImageBytes)
            {
                return Left(DocumentIngestionError(
                    DocumentIngestionErrorKind.RenderFailed,
                    s"Image exceeds the ${ImageNormalizer.MaxImageBytes / (1024 * 1024)} MB size limit"
                ))
            }
            val sourceBytes = Files.readAllBytes(path)
            if (requested == AutoType) transcribeAuto(sourceBytes, visionProvider, context)
            else transcribeExplicit(sourceBytes, requested, visionProvider, context)
        }
        catch
        {
            case NonFatal(error) =>
                val message = Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(240)
                Left(DocumentIngestionError(DocumentIngestionErrorKind.RenderFailed, message))
        }
    }

    /**
     *  Classifies and transcribes an image in automatic mode.
     *  @param sourceBytes     Original encoded image bytes.
     *  @param visionProvider  Vision-capable provider.
     *  @param context         Ingestion collaborators.
     *  @return                Transcription result or classified failure.
     */
    private def transcribeAuto(
        sourceBytes:    Array[Byte],
        visionProvider: LLMProvider,
        context:        DocumentIngestionContext
    ): Either[DocumentIngestionError, ImageTranscriptionResult] =
    {
        for
        {
            initial <- normalize(sourceBytes, DefaultImageDimension)
            detected <- classify(initial, visionProvider, context)
            transcriptionImage <-
                if (imageDimensionFor(detected) == DefaultImageDimension) Right(initial)
                else normalize(sourceBytes, imageDimensionFor(detected))
            result <- transcribeNormalized(
                transcriptionImage,
                detected,
                AutoType,
                visionProvider,
                context
            )
        }
        yield result
    }

    /**
     *  Transcribes an explicitly typed image without calling the classifier.
     *  @param sourceBytes     Original encoded image bytes.
     *  @param imageType       Explicit image type.
     *  @param visionProvider  Vision-capable provider.
     *  @param context         Ingestion collaborators.
     *  @return                Transcription result or classified failure.
     */
    private def transcribeExplicit(
        sourceBytes:    Array[Byte],
        imageType:      String,
        visionProvider: LLMProvider,
        context:        DocumentIngestionContext
    ): Either[DocumentIngestionError, ImageTranscriptionResult] =
    {
        for
        {
            normalized <- normalize(sourceBytes, imageDimensionFor(imageType))
            result     <- transcribeNormalized(normalized, imageType, imageType, visionProvider, context)
        }
        yield result
    }

    /**
     *  Normalizes image bytes and maps user-safe failures into ingestion errors.
     *  @param sourceBytes   Original encoded image bytes.
     *  @param maxDimension  Longest-side target in pixels.
     *  @return              Normalized image or ingestion failure.
     */
    private def normalize(sourceBytes: Array[Byte], maxDimension: Int): Either[DocumentIngestionError, NormalizedImage] =
        ImageNormalizer.normalizeToPNG(sourceBytes, maxDimension).left.map { message =>
            DocumentIngestionError(DocumentIngestionErrorKind.RenderFailed, message)
        }

    /**
     *  Runs the one-word classifier and records its vision usage under the
     *  `classifier` detail. Failures and unrecognized answers deliberately fall
     *  back to `unknown`, which selects the adaptive prompt.
     *
     *  @param image           Normalized 1200 px image.
     *  @param visionProvider  Vision-capable provider.
     *  @param context         Ingestion collaborators.
     *  @return                Effective detected type.
     */
    private def classify(
        image:          NormalizedImage,
        visionProvider: LLMProvider,
        context:        DocumentIngestionContext
    ): Either[DocumentIngestionError, String] =
    {
        val bodies = PageVisionTranscriber.transcribePages(
            totalPages    = 1,
            renderBatch   = (_, _) => List(image.pngBytes),
            llmProvider   = visionProvider,
            traceId       = context.traceId,
            prompt        = ClassifierPrompt,
            parallelism   = 1,
            debugImageDir = context.debugImageDir,
            debugStem     = classifierDebugStem(context.debugStem),
            onProgress    = (_, _) => (),
            onPageResult  = (_, result) => recordVision(context, visionProvider.modelName, "classifier", result)
        )
        val detected = bodies.headOption.flatMap(parseClassifier).getOrElse("unknown")
        TraceLogger.info(context.traceId, "image_type_classified",
            Map("tool" -> context.toolName, "detected_type" -> detected, "model" -> visionProvider.modelName))
        Right(detected)
    }

    /**
     *  Transcribes one normalized image with the selected prompt and wraps the
     *  result in canonical single-page pagination.
     *
     *  @param image           Normalized image for the vision call.
     *  @param detectedType    Effective type used for prompt selection.
     *  @param requestedType   Original requested type used for cache-key hashing.
     *  @param visionProvider  Vision-capable provider.
     *  @param context         Ingestion collaborators.
     *  @return                Canonical transcription result.
     */
    private def transcribeNormalized(
        image:          NormalizedImage,
        detectedType:   String,
        requestedType:  String,
        visionProvider: LLMProvider,
        context:        DocumentIngestionContext
    ): Either[DocumentIngestionError, ImageTranscriptionResult] =
    {
        val prompt = promptFor(detectedType)
        val pages = PageVisionTranscriber.transcribePages(
            totalPages    = 1,
            renderBatch   = (_, _) => List(image.pngBytes),
            llmProvider   = visionProvider,
            traceId       = context.traceId,
            prompt        = prompt,
            parallelism   = 1,
            debugImageDir = context.debugImageDir,
            debugStem     = context.debugStem,
            onProgress    = context.onProgress,
            onPageResult  = (page, result) => context.tokenAccounting.foreach(_.record(
                context.traceId,
                context.sessionId,
                LLMCallUsage.vision(context.toolName, visionProvider.modelName, page, result)
            ))
        )
        val pageBody = pages.headOption.map(_.trim).getOrElse("")
        if (pageBody.isEmpty || isTranscriptionFailure(pageBody))
        {
            val failure = if (pageBody.isEmpty) "Image transcription returned empty output" else pageBody.take(180)
            TraceLogger.warn(context.traceId, "image_transcription_failed",
                Map("tool" -> context.toolName, "detected_type" -> detectedType, "model" -> visionProvider.modelName))
            Left(DocumentIngestionError(
                DocumentIngestionErrorKind.TranscriptionFailed,
                failure
            ))
        }
        else
        {
            TraceLogger.info(context.traceId, "image_transcription_complete",
                Map(
                    "tool"          -> context.toolName,
                    "detected_type" -> detectedType,
                    "max_dimension" -> image.maxDimension.toString,
                    "model"         -> visionProvider.modelName
                ))
            Right(ImageTranscriptionResult(
                markdown     = PageVisionTranscriber.joinPages(pages),
                detectedType = detectedType,
                maxDimension = image.maxDimension,
                promptHash   = promptHashFor(requestedType, detectedType),
                visionModel  = visionProvider.modelName
            ))
        }
    }

    /**
     *  Reports whether one page body is the transcriber's failure placeholder
     *  rather than document content.
     *  @param body  Trimmed page body returned by the vision transcription layer.
     *  @return      `true` for `[Page 1: transcription failed …]` placeholders.
     */
    private def isTranscriptionFailure(body: String): Boolean =
        "(?is)^\\s*\\[page\\s+1\\s*:\\s*transcription failed\\b[^\\]]*\\]\\s*$".r.matches(body)

    /**
     *  Parses one classifier response into a supported detected type.
     *  @param response  Raw classifier Markdown/text response.
     *  @return          `handwritten`, `printed`, `newspaper`, `mixed`, or `other` when recognized.
     */
    private def parseClassifier(response: String): Option[String] =
        "(?i)\\b(handwritten|printed|newspaper|mixed|other)\\b".r
            .findFirstMatchIn(Option(response).getOrElse(""))
            .map(_.group(1).toLowerCase(java.util.Locale.ROOT))

    /**
     *  Records one non-page-shaped vision call through token accounting.
     *  @param context  Ingestion collaborators.
     *  @param model    Vision model name.
     *  @param detail   Usage detail such as `classifier`.
     *  @param result   Provider usage result.
     */
    private def recordVision(
        context: DocumentIngestionContext,
        model:   String,
        detail:  String,
        result:  agentica.llm.VisionResult
    ): Unit =
        context.tokenAccounting.foreach(_.record(
            context.traceId,
            context.sessionId,
            LLMCallUsage.visionDetail(context.toolName, model, detail, result)
        ))

    /**
     *  Builds the debug filename stem for classifier input images.
     *  @param stem  Document debug stem.
     *  @return      Classifier-specific stem.
     */
    private def classifierDebugStem(stem: String): String =
        if (stem.isEmpty) "image-classifier" else stem + "-classifier"
}

/**
 *  Hidden sidecar metadata cache for image-to-Markdown conversions.
 */
object ImageConversionCache
{
    /** Current metadata schema version. */
    val SchemaVersion: Int = 1

    /**
     *  Returns the hidden cache-metadata sidecar for one Markdown conversion.
     *  @param markdownPath  Converted Markdown path.
     *  @return              `.<markdown-name>.meta.json` beside the Markdown file.
     */
    def metadataPath(markdownPath: Path): Path =
    {
        val name = "." + markdownPath.getFileName.toString + ".meta.json"
        Option(markdownPath.getParent).getOrElse(Paths.get("")).resolve(name)
    }

    /**
     *  Writes a converted Markdown file and its validating metadata sidecar.
     *  Both destinations are root-contained atomic writes and must not be
     *  symbolic links.
     *
     *  @param markdownPath  Converted Markdown destination.
     *  @param markdown      Canonical Markdown content.
     *  @param metadata      Metadata values validating the conversion cache.
     *  @param workspaceRoot Trusted root that must contain both outputs.
     *  @throws java.io.IOException when either destination is unsafe or cannot be written.
     */
    def writeConversion(
        markdownPath:  Path,
        markdown:      String,
        metadata:      ImageConversionMetadata,
        workspaceRoot: Path
    ): Unit =
    {
        val markdownTarget = SecureFiles.validateWritableWithin(workspaceRoot, markdownPath)
        SecureFiles.validateWritableWithin(workspaceRoot, metadataPath(markdownPath))
        SecureFiles.writeStringWithin(workspaceRoot, markdownTarget, markdown)
        write(markdownPath, metadata, workspaceRoot)
    }

    /**
     *  Writes image conversion metadata beside its Markdown conversion.
     *  @param markdownPath  Converted Markdown path.
     *  @param metadata      Metadata values validating the conversion cache.
     *  @param workspaceRoot Trusted root that must contain the sidecar.
     *  @throws java.io.IOException when the sidecar is unsafe or cannot be written.
     */
    def write(markdownPath: Path, metadata: ImageConversionMetadata, workspaceRoot: Path): Unit =
        SecureFiles.writeStringWithin(
            workspaceRoot,
            metadataPath(markdownPath),
            upickle.default.write(metadata, indent = 2)
        )

    /**
     *  Reads image conversion metadata when present, well formed, and not
     *  hidden behind a symbolic link.
     *  @param markdownPath  Converted Markdown path.
     *  @return              Parsed metadata, or `None` for missing/malformed sidecars.
     */
    def read(markdownPath: Path): Option[ImageConversionMetadata] =
    {
        val path = metadataPath(markdownPath)
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) None
        else
        {
            try Some(upickle.default.read[ImageConversionMetadata](Files.readString(path, StandardCharsets.UTF_8)))
            catch case NonFatal(_) => None
        }
    }

    /**
     *  Validates a cached Markdown conversion against the image source, current
     *  vision model, prompt definitions, requested type, and dimension policy.
     *  A valid cache must be a non-symlink, fresh, canonical single-page
     *  conversion with searchable body text and a metadata sidecar whose
     *  complete cache key matches.
     *
     *  @param markdownPath  Candidate converted Markdown path.
     *  @param sourcePath    Source image path.
     *  @param requestedType Requested type for the current call (`auto` or explicit).
     *  @param visionModel   Currently selected vision model.
     *  @return              Valid metadata when the cache may be reused.
     */
    def valid(
        markdownPath:  Path,
        sourcePath:    Path,
        requestedType: String,
        visionModel:   String
    ): Option[ImageConversionMetadata] =
    {
        try
        {
            if (!Files.isRegularFile(markdownPath) || Files.isSymbolicLink(markdownPath) ||
                !Files.isRegularFile(sourcePath) || Files.isSymbolicLink(sourcePath)) None
            else if (Files.isSymbolicLink(metadataPath(markdownPath))) None
            else if (Files.size(markdownPath) == 0) None
            else if (Files.getLastModifiedTime(markdownPath).toMillis < Files.getLastModifiedTime(sourcePath).toMillis) None
            else if (!hasUsableSinglePageMarkdown(markdownPath)) None
            else
            {
                val sourceMtime = Files.getLastModifiedTime(sourcePath).toMillis
                val requested   = ImageTranscription.normalizeRequestedType(requestedType)
                read(markdownPath).filter { metadata =>
                    metadata.schemaVersion == SchemaVersion &&
                        metadata.sourceMtime == sourceMtime &&
                        metadata.visionModel == visionModel &&
                        metadata.requestedType == requested &&
                        ImageTranscription.DetectedTypes.contains(metadata.detectedType) &&
                        metadata.maxDimension == ImageTranscription.imageDimensionFor(metadata.detectedType) &&
                        metadata.promptHash == ImageTranscription.promptHashFor(requested, metadata.detectedType)
                }
            }
        }
        catch
        {
            case NonFatal(_) => None
        }
    }

    /**
     *  Reports whether a Markdown cache entry is canonical single-page output
     *  with searchable content rather than an empty, malformed, or failed
     *  transcription placeholder.
     *
     *  @param markdownPath  Candidate converted Markdown path.
     *  @return              `true` when the body may be reused as image content.
     */
    private def hasUsableSinglePageMarkdown(markdownPath: Path): Boolean =
        try
        {
            val markdown = Files.readString(markdownPath, StandardCharsets.UTF_8)
            DocumentProvenance.hasUsableSinglePageMarkdown(markdown)
        }
        catch
        {
            case NonFatal(_) => false
        }
}
