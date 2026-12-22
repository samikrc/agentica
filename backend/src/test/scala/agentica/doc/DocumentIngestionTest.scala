package agentica.doc

import agentica.llm.{LLMProvider, LLMResponse, ToolSpec, VisionResult}
import agentica.session.Message
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.atomic.AtomicInteger

/** Unit tests for shared document ingestion, provider resolution, and PDF fallback. */
class DocumentIngestionTest extends AnyFunSuite
{

    private class StubVisionProvider(
        override val supportsVision: Boolean,
        val modelName: String,
        val callCount: AtomicInteger = AtomicInteger(0)
    ) extends LLMProvider
    {
        override def completeVision(base64Image: String, prompt: String): VisionResult =
        {
            callCount.incrementAndGet()
            VisionResult("## Stub page\n\n" + "transcribed content ".repeat(8), Some(100), Some(20), 5L, Some("stop"))
        }

        /** Throws because chat completions are not used by this test double. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            throw UnsupportedOperationException("not used")

        override def streamResponses(
            input: List[Message],
            onToken: String => Unit,
            previousResponseId: Option[String],
            tools: List[ToolSpec]
        ): LLMResponse =
            throw UnsupportedOperationException("not used")
    }

    private val textProvider = new StubVisionProvider(false, "text-model")

    /**
     *  Builds ingestion collaborators.
     *  @param llm  Primary provider.
     *  @param vlm  Optional configured vision candidate.
     *  @return     Ingestion context.
     */
    private def context(llm: LLMProvider, vlm: Option[LLMProvider] = None): DocumentIngestionContext =
        DocumentIngestionContext(
            toolName        = "test_ingestion",
            llmProvider     = llm,
            vlmProvider     = vlm,
            traceId         = "ingestion-test",
            sessionId       = "s1",
            parallelism     = 1,
            debugImageDir   = None,
            debugStem       = "test",
            tokenAccounting = None
        )

    /**
     *  Copies the PDF fixture into a temporary directory.
     *  @param dir  Destination directory.
     *  @return     Copied PDF path.
     */
    private def pdfFixture(dir: Path): Path =
    {
        val source = Paths.get(getClass.getResource("/eval/IT Support Analyst - India.pdf").toURI)
        Files.copy(source, dir.resolve("doc.pdf"))
    }

    test("a configured non-vision VLM is skipped in favor of a vision-capable primary LLM") {
        val dir = Files.createTempDirectory("ingestion-provider")
        try
        {
            val pdf = pdfFixture(dir)
            val primaryCalls = AtomicInteger(0)
            val primary = new StubVisionProvider(true, "primary-vision", primaryCalls)
            val configuredVlm = new StubVisionProvider(false, "configured-text-vlm")

            val result = DocumentIngestion.transcribe(
                pdf,
                DocumentFormat.PDF,
                enrichImages = true,
                allowPDFTextFallback = false,
                context(primary, Some(configuredVlm))
            )

            assert(result.isRight)
            val document = result.toOption.get
            assert(document.conversion == DocumentConversion.Vision)
            assert(document.visionModel.contains("primary-vision"))
            assert(primaryCalls.get() > 0)
        }
        finally deleteRecursively(dir)
    }

    test("PDF falls back to a paginated text layer when no vision provider exists") {
        val dir = Files.createTempDirectory("ingestion-fallback")
        try
        {
            val pdf = pdfFixture(dir)
            val result = DocumentIngestion.transcribe(
                pdf,
                DocumentFormat.PDF,
                enrichImages = true,
                allowPDFTextFallback = true,
                context(textProvider)
            )

            assert(result.isRight)
            val document = result.toOption.get
            assert(document.conversion == DocumentConversion.TextLayer)
            assert(document.pageCount > 0)
            assert(document.markdown.startsWith("<!-- page 1 -->"))
            assert(!document.markdown.contains("<!-- page 0 -->"))
        }
        finally deleteRecursively(dir)
    }

    test("PDF without a vision provider fails when text fallback is disabled") {
        val dir = Files.createTempDirectory("ingestion-no-fallback")
        try
        {
            val pdf = pdfFixture(dir)
            val result = DocumentIngestion.transcribe(
                pdf,
                DocumentFormat.PDF,
                enrichImages = true,
                allowPDFTextFallback = false,
                context(textProvider)
            )

            assert(result.isLeft)
            assert(result.left.toOption.get.kind == DocumentIngestionErrorKind.VisionUnavailable)
        }
        finally deleteRecursively(dir)
    }

    test("DOCX without a vision provider fails before rendering") {
        val result = DocumentIngestion.transcribe(
            Paths.get("/tmp/nonexistent.docx"),
            DocumentFormat.DOCX,
            enrichImages = true,
            allowPDFTextFallback = true,
            context(textProvider)
        )

        assert(result.isLeft)
        assert(result.left.toOption.get.kind == DocumentIngestionErrorKind.VisionUnavailable)
    }

    test("stub conversion preserves page markers without invoking vision") {
        val dir = Files.createTempDirectory("ingestion-stub")
        try
        {
            val pdf = pdfFixture(dir)
            val calls = AtomicInteger(0)
            val provider = new StubVisionProvider(true, "unused-vision", calls)
            val result = DocumentIngestion.transcribe(
                pdf,
                DocumentFormat.PDF,
                enrichImages = false,
                allowPDFTextFallback = false,
                context(provider)
            )

            assert(result.isRight)
            val document = result.toOption.get
            assert(document.conversion == DocumentConversion.Stub)
            assert(document.pageCount > 0)
            assert(document.markdown.contains("vision enrichment skipped"))
            assert(calls.get() == 0)
        }
        finally deleteRecursively(dir)
    }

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
