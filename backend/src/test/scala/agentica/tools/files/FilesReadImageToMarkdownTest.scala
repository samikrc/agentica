package agentica.tools.files

import agentica.agent.AgentEvent
import agentica.doc.{ImageConversionCache, ImageNormalizer, ImageTranscription}
import agentica.llm.{LLMProvider, LLMResponse, ToolSpec, VisionResult}
import agentica.observability.TokenAccounting
import agentica.permissions.{GrantDecision, PermissionCoordinator, ScopeStore}
import agentica.session.{MemoryStore, Message, RunStore, Session, TokenUsage}
import agentica.shell.SessionScratchpad
import agentica.tools.{DataServices, ErrorCode, ExecutionContext, FilesError, ModelProviders, PermissionServices, ToolBody, ToolStatus}
import org.scalatest.funsuite.AnyFunSuite
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.{Files, Path, Paths}
import javax.imageio.ImageIO
import scala.collection.mutable.ListBuffer

/** Unit tests for `files_read_image_to_markdown` conversion, caching, permissions, and rendering. */
class FilesReadImageToMarkdownTest extends AnyFunSuite
{
    /** Scripted vision provider that classifies first and transcribes second. */
    private class ScriptedVisionProvider(model: String = "vlm-a", vision: Boolean = true) extends LLMProvider
    {
        val modelName: String = model
        val prompts: ListBuffer[String] = ListBuffer.empty
        override val supportsVision: Boolean = vision

        override def completeVision(base64Image: String, prompt: String): VisionResult =
        {
            prompts += prompt
            val text =
                if (prompt == ImageTranscription.ClassifierPrompt) "printed"
                else "Transcribed printed image text with enough detail to remain useful in the Markdown cache."
            VisionResult(text, Some(30), Some(8), 3L, Some("stop"))
        }

        /** Throws because chat completions are not used by this test double. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            throw UnsupportedOperationException("not used")
    }

    /** Scope store that grants every permission. */
    private val allGrants: ScopeStore = new ScopeStore
    {
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean = true
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit = ()
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
        def deleteForSession(sessionId: String): Unit = ()
    }

    test("validate accepts supported image extensions and rejects invalid image_type values") {
        assert(FilesReadImageToMarkdown.validate(Map("path" -> "notes.png")).toOption.get.imageType == "auto")
        assert(FilesReadImageToMarkdown.validate(Map("path" -> "scan.TIFF", "image_type" -> "mixed")).toOption.get.imageType == "mixed")
        assert(FilesReadImageToMarkdown.validate(Map("path" -> "notes.pdf")).isLeft)
        assert(FilesReadImageToMarkdown.validate(Map("path" -> "notes.png", "image_type" -> "screenshot")).isLeft)
    }

    test("generates canonical Markdown, metadata sidecar, and classifier/transcription accounting") {
        withWorkspace { ws =>
            writePng(ws.resolve("note.png"), 300, 180)
            val provider = ScriptedVisionProvider()
            val recorded = ListBuffer.empty[TokenUsage]
            val runStore = new RunStore()
            {
                override def insertTokenUsage(u: TokenUsage): Unit = recorded += u
            }
            val context = ctx(ws, provider).copy(tokenAccounting = Some(TokenAccounting(runStore)))
            val input = FilesReadImageToMarkdownInput(Paths.get("note.png"), "auto")
            val output = FilesReadImageToMarkdown.execute(input, context)

            assert(output.error.isEmpty, s"unexpected error: ${output.error}")
            assert(output.wasRegenerated)
            assert(output.markdownPath == "note.md")
            assert(output.detectedType == "printed")
            assert(output.maxDimension == 1200)
            assert(output.pageCount == 1)
            assert(provider.prompts == List(ImageTranscription.ClassifierPrompt, ImageTranscription.PrintedDocumentPrompt))
            assert(recorded.size == 2, "classifier and transcription are separate vision calls")
            assert(recorded.forall(_.kind == "vision"))
            assert(recorded.forall(_.tool == "files_read_image_to_markdown"))

            val markdown = Files.readString(ws.resolve("note.md"))
            assert(markdown.startsWith("<!-- page 1 -->"))
            assert(!markdown.contains("<!-- page 0 -->"))
            val metadata = ws.resolve(".note.md.meta.json")
            assert(Files.exists(metadata))
            val metadataJson = ujson.read(Files.readString(metadata))
            assert(metadataJson("sourceMtime").num.toLong == Files.getLastModifiedTime(ws.resolve("note.png")).toMillis)
            assert(metadataJson("visionModel").str == "vlm-a")
            assert(metadataJson("requestedType").str == "auto")
            assert(metadataJson("detectedType").str == "printed")
            assert(metadataJson("maxDimension").num.toInt == 1200)
        }
    }

    test("cache hit reuses Markdown without another vision call and omits the permission target") {
        withWorkspace { ws =>
            writePng(ws.resolve("cache.png"), 200, 120)
            val provider = ScriptedVisionProvider()
            val context = ctx(ws, provider)
            val input = FilesReadImageToMarkdownInput(Paths.get("cache.png"), "auto")

            assert(FilesReadImageToMarkdown.permissionTarget(input, context).exists(_.grantKey == "."))
            val first = FilesReadImageToMarkdown.execute(input, context)
            assert(first.error.isEmpty)
            val calls = provider.prompts.size

            val second = FilesReadImageToMarkdown.execute(input, context)
            assert(second.error.isEmpty)
            assert(!second.wasRegenerated)
            assert(provider.prompts.size == calls, "valid metadata cache must not invoke the VLM")
            assert(FilesReadImageToMarkdown.permissionTarget(input, context).isEmpty)
        }
    }

    test("changing image_type or vision model invalidates the conversion cache") {
        withWorkspace { ws =>
            writePng(ws.resolve("change.png"), 200, 120)
            val providerA = ScriptedVisionProvider("vlm-a")
            val auto = FilesReadImageToMarkdownInput(Paths.get("change.png"), "auto")
            assert(FilesReadImageToMarkdown.execute(auto, ctx(ws, providerA)).error.isEmpty)
            val autoCalls = providerA.prompts.size

            val printed = FilesReadImageToMarkdownInput(Paths.get("change.png"), "printed")
            val typeChanged = FilesReadImageToMarkdown.execute(printed, ctx(ws, providerA))
            assert(typeChanged.wasRegenerated, "requested type participates in the cache key")
            assert(providerA.prompts.size == autoCalls + 1, "explicit type should transcribe once without classifying")

            val providerB = ScriptedVisionProvider("vlm-b")
            val modelChanged = FilesReadImageToMarkdown.execute(printed, ctx(ws, providerB))
            assert(modelChanged.wasRegenerated, "vision model participates in the cache key")
            assert(providerB.prompts.size == 1)
        }
    }

    test("path escape, missing file, oversize image, unreadable image, and missing vision return structured errors") {
        withWorkspace { ws =>
            val provider = ScriptedVisionProvider()
            val escaped = FilesReadImageToMarkdown.execute(
                FilesReadImageToMarkdownInput(Paths.get("../outside.png"), "auto"), ctx(ws, provider))
            assert(escaped.error.contains(FilesError.PathEscaped))

            val missing = FilesReadImageToMarkdown.execute(
                FilesReadImageToMarkdownInput(Paths.get("missing.png"), "auto"), ctx(ws, provider))
            assert(missing.error.contains(FilesError.NotFound))

            Files.write(ws.resolve("large.png"), new Array[Byte](ImageNormalizer.MaxImageBytes.toInt + 1))
            val large = FilesReadImageToMarkdown.execute(
                FilesReadImageToMarkdownInput(Paths.get("large.png"), "auto"), ctx(ws, provider))
            assert(large.error.exists {
                case FilesError.IoError(message) => message.contains("10 MB")
                case _ => false
            })

            Files.writeString(ws.resolve("broken.png"), "not an image")
            val broken = FilesReadImageToMarkdown.execute(
                FilesReadImageToMarkdownInput(Paths.get("broken.png"), "auto"), ctx(ws, provider))
            assert(broken.error.exists {
                case FilesError.IoError(message) => message.contains("Image conversion failed")
                case _ => false
            })

            val textOnly = ScriptedVisionProvider(vision = false)
            val noVision = FilesReadImageToMarkdown.execute(
                FilesReadImageToMarkdownInput(Paths.get("note.png"), "auto"), ctx(ws, textOnly))
            writePng(ws.resolve("note.png"), 100, 80)
            val noVisionAfterWrite = FilesReadImageToMarkdown.execute(
                FilesReadImageToMarkdownInput(Paths.get("note.png"), "auto"), ctx(ws, textOnly))
            assert(noVisionAfterWrite.error.exists {
                case FilesError.IoError(message) => message.contains("Vision LLM required") && message.contains("Settings")
                case _ => false
            })
        }
    }

    test("symlink Markdown destinations are rejected without writing outside the workspace") {
        withWorkspace { ws =>
            writePng(ws.resolve("note.png"), 200, 120)
            val outside = Files.createTempFile("agentica-image-md-outside", ".txt")
            try
            {
                Files.writeString(outside, "outside content")
                try Files.createSymbolicLink(ws.resolve("note.md"), outside)
                catch
                {
                    case _: Exception => cancel("symbolic links are unavailable on this platform")
                }

                val provider = ScriptedVisionProvider()
                val output = FilesReadImageToMarkdown.execute(
                    FilesReadImageToMarkdownInput(Paths.get("note.png"), "auto"),
                    ctx(ws, provider)
                )

                assert(output.error.exists {
                    case FilesError.IoError(message) => message.contains("symbolic link")
                    case _ => false
                }, s"symlink destination must fail conversion, got ${output.error}")
                assert(Files.readString(outside) == "outside content", "the symlink target must remain unchanged")
                assert(Files.isSymbolicLink(ws.resolve("note.md")), "the pre-existing symlink entry must remain in place")
                assert(!Files.exists(ws.resolve(".note.md.meta.json")), "metadata must not be written after Markdown rejection")
                assert(provider.prompts.isEmpty, "unsafe destinations must fail before spending vision tokens")
            }
            finally Files.deleteIfExists(outside)
        }
    }

    test("render exposes markdown path, detected type, dimensions, cache status, and files_read guidance") {
        withWorkspace { ws =>
            writePng(ws.resolve("photo.jpg"), 200, 120)
            val context = ctx(ws, ScriptedVisionProvider())
            val input = FilesReadImageToMarkdownInput(Paths.get("photo.jpg"), "auto")
            val generated = FilesReadImageToMarkdown.render(FilesReadImageToMarkdown.execute(input, context), context)

            assert(generated.status == ToolStatus.Ok)
            assert(generated.metadata("markdown_path") == "photo.md")
            assert(generated.metadata("detected_type") == "printed")
            assert(generated.metadata("max_dimension") == "1200")
            assert(generated.metadata("pages") == "1")
            assert(generated.metadata("cache_status") == "generated")
            assert(generated.metadata.contains("size"))
            generated.body match
            {
                case Some(ToolBody.Inline(text)) =>
                    assert(text.contains("files_read path=\"photo.md\""))
                    assert(!text.contains("use files_read path=\"photo.jpg\""))
                case other => fail(s"expected inline conversion guidance, got $other")
            }

            val cached = FilesReadImageToMarkdown.render(FilesReadImageToMarkdown.execute(input, context), context)
            assert(cached.metadata("cache_status") == "cached")
        }
    }

    /** Builds an execution context rooted at a temporary workspace. */
    private def ctx(root: Path, provider: LLMProvider): ExecutionContext =
        ExecutionContext(
            session     = Session("s1", "Test", "", "", "test-model", Some(root.toString)),
            traceId     = "image-tool-test",
            onEvent     = (_: AgentEvent) => (),
            permissions = PermissionServices(
                scopeStore  = allGrants,
                coordinator = new PermissionCoordinator("image-tool-test")
            ),
            data        = DataServices(
                scratchpad  = SessionScratchpad(),
                memoryStore = MemoryStore.Empty
            ),
            models      = ModelProviders(llm = provider, vlm = Some(provider))
        )

    /** Writes a solid-color PNG image to `path`. */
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

    /** Runs `f` with a fresh temporary workspace that is recursively deleted. */
    private def withWorkspace[A](f: Path => A): A =
    {
        val ws = Files.createTempDirectory("agentica-image-md-test")
        try f(ws)
        finally deleteRecursively(ws)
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
