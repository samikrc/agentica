package agentica.doc

import agentica.llm.{LLMProvider, LLMResponse, ToolSpec, VisionResult}
import agentica.session.Message
import org.scalatest.funsuite.AnyFunSuite
import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.file.{Files, Path}
import java.util.Base64
import javax.imageio.ImageIO
import scala.collection.mutable.ListBuffer

/** Unit tests for image-type classification, prompt selection, and conversion-cache metadata. */
class ImageTranscriptionTest extends AnyFunSuite
{
    /** Vision provider double that classifies with a scripted answer and records every image. */
    private class ScriptedVisionProvider(classification: String, transcription: String = "Transcribed image content with enough text to form a useful Markdown cache entry.") extends LLMProvider
    {
        val modelName: String = "scripted-vlm"
        val prompts:    ListBuffer[String] = ListBuffer.empty
        val dimensions: ListBuffer[(Int, Int)] = ListBuffer.empty
        val images:     ListBuffer[String] = ListBuffer.empty

        override val supportsVision: Boolean = true

        override def completeVision(base64Image: String, prompt: String): VisionResult =
        {
            prompts += prompt
            images += base64Image
            val bytes = Base64.getDecoder.decode(base64Image.dropWhile(_ != ',').drop(1))
            val image = ImageIO.read(new ByteArrayInputStream(bytes))
            dimensions += ((image.getWidth, image.getHeight))
            val answer =
                if (prompt == ImageTranscription.ClassifierPrompt) classification
                else transcription
            VisionResult(answer, Some(10), Some(4), 2L, Some("stop"))
        }

        /** Throws because chat completions are not used by this test double. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            throw UnsupportedOperationException("not used")
    }

    test("auto newspaper classification re-normalizes from the original at 1600 px") {
        withImage(width = 2000, height = 1000) { image =>
            val provider = ScriptedVisionProvider("newspaper")
            val result = DocumentIngestion.transcribe(
                image,
                DocumentFormat.IMAGE,
                enrichImages = true,
                allowPDFTextFallback = false,
                context(provider),
                imageType = "auto"
            )

            assert(result.isRight, s"ingestion failed: ${result.left.toOption.getOrElse("")}")
            val document = result.toOption.get
            assert(document.imageType.contains("newspaper"))
            assert(document.maxDimension.contains(1600))
            assert(document.markdown.startsWith(PageVisionTranscriber.pageMarker(1)))
            assert(provider.prompts == List(ImageTranscription.ClassifierPrompt, ImageTranscription.NewspaperPrompt))
            assert(provider.dimensions == List((1200, 600), (1600, 800)))
        }
    }

    test("auto printed classification reuses the same 1200 px normalization") {
        withImage(width = 2000, height = 1000) { image =>
            val provider = ScriptedVisionProvider("printed")
            val result = DocumentIngestion.transcribe(
                image,
                DocumentFormat.IMAGE,
                enrichImages = true,
                allowPDFTextFallback = false,
                context(provider),
                imageType = "auto"
            )

            assert(result.isRight)
            assert(result.toOption.get.imageType.contains("printed"))
            assert(provider.prompts == List(ImageTranscription.ClassifierPrompt, ImageTranscription.PrintedDocumentPrompt))
            assert(provider.dimensions == List((1200, 600), (1200, 600)))
            assert(provider.images(0) == provider.images(1), "printed images must reuse the classifier normalization")
        }
    }

    test("explicit mixed type skips the classifier and normalizes once at 1600 px") {
        withImage(width = 2000, height = 1000) { image =>
            val provider = ScriptedVisionProvider("unused")
            val result = DocumentIngestion.transcribe(
                image,
                DocumentFormat.IMAGE,
                enrichImages = true,
                allowPDFTextFallback = false,
                context(provider),
                imageType = "mixed"
            )

            assert(result.isRight)
            assert(result.toOption.get.imageType.contains("mixed"))
            assert(provider.prompts == List(ImageTranscription.MixedPrompt))
            assert(provider.dimensions == List((1600, 800)))
        }
    }

    test("unrecognized classifier output falls back to the adaptive prompt") {
        withImage(width = 1200, height = 800) { image =>
            val provider = ScriptedVisionProvider("not a useful answer")
            val result = DocumentIngestion.transcribe(
                image,
                DocumentFormat.IMAGE,
                enrichImages = true,
                allowPDFTextFallback = false,
                context(provider),
                imageType = "auto"
            )

            assert(result.isRight)
            assert(result.toOption.get.imageType.contains("unknown"))
            assert(provider.prompts == List(ImageTranscription.ClassifierPrompt, ImageTranscription.AdaptivePrompt))
        }
    }

    test("transcription failure placeholders are ingestion failures rather than cacheable Markdown") {
        withImage(width = 100, height = 80) { image =>
            val provider = ScriptedVisionProvider("printed", "[Page 1: transcription failed — timeout]")
            val result = DocumentIngestion.transcribe(
                image,
                DocumentFormat.IMAGE,
                enrichImages = true,
                allowPDFTextFallback = false,
                context(provider),
                imageType = "auto"
            )

            assert(result.isLeft, "failure placeholder output must not become a successful conversion")
            assert(result.left.toOption.get.kind == DocumentIngestionErrorKind.TranscriptionFailed)
        }
    }

    test("image ingestion without a vision provider returns VisionUnavailable") {
        withImage(width = 100, height = 80) { image =>
            val textOnly = new ScriptedVisionProvider("unused")
            {
                override val supportsVision: Boolean = false
                override val modelName: String = "text-only"
            }
            val result = DocumentIngestion.transcribe(
                image,
                DocumentFormat.IMAGE,
                enrichImages = true,
                allowPDFTextFallback = true,
                context(textOnly),
                imageType = "auto"
            )

            assert(result.isLeft)
            assert(result.left.toOption.get.kind == DocumentIngestionErrorKind.VisionUnavailable)
        }
    }

    test("image cache metadata validates the complete key and rejects mismatches") {
        withTempDir { dir =>
            val source = writePng(dir.resolve("note.png"), 100, 80)
            val markdown = dir.resolve("note.md")
            Files.writeString(markdown, "<!-- page 1 -->\n\nConverted text")
            val sourceMtime = Files.getLastModifiedTime(source).toMillis
            val metadata = ImageConversionMetadata(
                schemaVersion = ImageConversionCache.SchemaVersion,
                sourceMtime    = sourceMtime,
                visionModel    = "vlm-a",
                promptHash     = ImageTranscription.promptHashFor("auto", "printed"),
                requestedType  = "auto",
                detectedType   = "printed",
                maxDimension   = 1200
            )
            ImageConversionCache.write(markdown, metadata, dir)

            assert(ImageConversionCache.valid(markdown, source, "auto", "vlm-a").contains(metadata))
            assert(ImageConversionCache.valid(markdown, source, "printed", "vlm-a").isEmpty, "requested type must be part of the key")
            assert(ImageConversionCache.valid(markdown, source, "auto", "vlm-b").isEmpty, "vision model must be part of the key")

            ImageConversionCache.write(markdown, metadata.copy(promptHash = "tampered"), dir)
            assert(ImageConversionCache.valid(markdown, source, "auto", "vlm-a").isEmpty, "prompt hash must be part of the key")
            ImageConversionCache.write(markdown, metadata.copy(maxDimension = 1600), dir)
            assert(ImageConversionCache.valid(markdown, source, "auto", "vlm-a").isEmpty, "dimension policy must match the detected type")
        }
    }

    test("image cache rejects marker-only, failed-placeholder, and symlink Markdown") {
        withTempDir { dir =>
            val source = writePng(dir.resolve("note.png"), 100, 80)
            val markdown = dir.resolve("note.md")
            val metadata = ImageConversionMetadata(
                schemaVersion = ImageConversionCache.SchemaVersion,
                sourceMtime    = Files.getLastModifiedTime(source).toMillis,
                visionModel    = "vlm-a",
                promptHash     = ImageTranscription.promptHashFor("auto", "printed"),
                requestedType  = "auto",
                detectedType   = "printed",
                maxDimension   = 1200
            )

            Files.writeString(markdown, "<!-- page 1 -->\n\n")
            ImageConversionCache.write(markdown, metadata, dir)
            assert(ImageConversionCache.valid(markdown, source, "auto", "vlm-a").isEmpty,
                "marker-only Markdown must not be a reusable conversion")

            Files.writeString(markdown, PageVisionTranscriber.joinPages(List("[Page 1: transcription failed — timeout]")))
            assert(ImageConversionCache.valid(markdown, source, "auto", "vlm-a").isEmpty,
                "transcription failure placeholders must not be reusable conversions")

            val goodMarkdown = PageVisionTranscriber.joinPages(List("useful converted text"))
            val outside = dir.resolve("outside.md")
            Files.writeString(outside, goodMarkdown)
            Files.delete(markdown)
            try Files.createSymbolicLink(markdown, outside)
            catch
            {
                case _: Exception => cancel("symbolic links are unavailable on this platform")
            }
            assert(ImageConversionCache.valid(markdown, source, "auto", "vlm-a").isEmpty,
                "a symlink Markdown cache entry must be rejected even when its target is valid")
        }
    }

    test("cache write preflights a symlink metadata sidecar before publishing Markdown") {
        withTempDir { dir =>
            val markdown = dir.resolve("note.md")
            val outside = Files.createTempFile("agentica-image-meta-outside", ".json")
            try
            {
                Files.writeString(outside, "{}")
                val metadataLink = ImageConversionCache.metadataPath(markdown)
                try Files.createSymbolicLink(metadataLink, outside)
                catch
                {
                    case _: Exception => cancel("symbolic links are unavailable on this platform")
                }
                val metadata = ImageConversionMetadata(
                    schemaVersion = ImageConversionCache.SchemaVersion,
                    sourceMtime    = 1L,
                    visionModel    = "vlm-a",
                    promptHash     = "hash",
                    requestedType  = "auto",
                    detectedType   = "printed",
                    maxDimension   = 1200
                )

                val error = intercept[java.io.IOException] {
                    ImageConversionCache.writeConversion(markdown,
                        PageVisionTranscriber.joinPages(List("converted text")), metadata, dir)
                }
                assert(error.getMessage.contains("symbolic link"))
                assert(!Files.exists(markdown), "Markdown must not be published when its metadata destination is unsafe")
                assert(Files.readString(outside) == "{}", "the metadata symlink target must remain unchanged")
            }
            finally Files.deleteIfExists(outside)
        }
    }

    /** Builds ingestion collaborators for a provider. */
    private def context(provider: LLMProvider): DocumentIngestionContext =
        DocumentIngestionContext(
            toolName        = "image_test",
            llmProvider     = provider,
            vlmProvider     = Some(provider),
            traceId         = "image-test",
            sessionId       = "s1",
            parallelism     = 1,
            debugImageDir   = None,
            debugStem       = "image",
            tokenAccounting = None
        )

    /** Runs `f` with a temporary PNG image. */
    private def withImage(width: Int, height: Int)(f: Path => Unit): Unit =
        withTempDir { dir => f(writePng(dir.resolve("source.png"), width, height)) }

    /** Writes a solid-color PNG fixture. */
    private def writePng(path: Path, width: Int, height: Int): Path =
    {
        val image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.setColor(java.awt.Color.WHITE)
        graphics.fillRect(0, 0, width, height)
        graphics.dispose()
        val output = new ByteArrayOutputStream()
        ImageIO.write(image, "PNG", output)
        Files.write(path, output.toByteArray)
        path
    }

    /** Runs `f` with a temporary directory that is deleted recursively. */
    private def withTempDir[A](f: Path => A): A =
    {
        val dir = Files.createTempDirectory("image-transcription-test")
        try f(dir)
        finally deleteRecursively(dir)
    }

    /** Deletes a directory recursively when it exists. */
    private def deleteRecursively(dir: Path): Unit =
        if (Files.exists(dir))
        {
            val stream = Files.walk(dir)
            try stream.sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))
            finally stream.close()
        }
}
