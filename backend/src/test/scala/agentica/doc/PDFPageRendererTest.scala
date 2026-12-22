package agentica.doc

import agentica.llm.{LLMProvider, LLMResponse, ToolSpec, VisionResult}
import agentica.session.Message
import org.scalatest.funsuite.AnyFunSuite
import java.nio.file.Paths

/**
 *  Tests for [[PDFPageRenderer]] and the Vision ingestion pipeline.
 *
 *  Uses the fixture PDF at src/test/resources/eval/IT Support Analyst - India.pdf.
 *
 *  Covers:
 *  - PDFBox class initialisation (catches NoClassDefFoundError for LogManager)
 *  - AWT headless rendering (catches hangs if java.awt.headless is not set)
 *  - Full Vision pipeline via a stub LLMProvider
 */
class PDFPageRendererTest extends AnyFunSuite
{

    private val pdfResource = "/eval/IT Support Analyst - India.pdf"

    /** Resolves the PDF fixture used by rendering tests. */
    private def pdfPath =
        Paths.get(getClass.getResource(pdfResource).toURI)

    /** Stub LLM that returns a fixed Markdown string for every vision call. */
    private class StubVisionProvider extends LLMProvider
    {
        val modelName: String = "stub-vision"
        override val supportsVision: Boolean = true

        override def completeVision(base64Image: String, prompt: String): VisionResult =
            VisionResult("## Stub page\n\nThis is stub Markdown returned by the test double.",
                Some(10), Some(5), 0L, Some("stop"))

        /** Throws because chat completions are not used by this test double. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            throw UnsupportedOperationException("not used in vision tests")

        override def streamResponses(
            input:              List[Message],
            onToken:            String => Unit,
            previousResponseId: Option[String],
            tools:              List[ToolSpec]
        ): LLMResponse =
            throw UnsupportedOperationException("not used in vision tests")
    }

    test("PDFPageRenderer: PDFBox initialises without NoClassDefFoundError") {
        // Directly exercises the PDFBox class-init path that was failing with
        // NoClassDefFoundError for org.apache.logging.log4j.LogManager.
        val images = PDFPageRenderer.renderToImages(pdfPath)
        assert(images.nonEmpty, "PDF must produce at least one page image")
    }

    test("PDFPageRenderer: each page image is a non-empty PNG byte array") {
        val images = PDFPageRenderer.renderToImages(pdfPath)
        images.zipWithIndex.foreach { case (bytes, i) =>
            assert(bytes.length > 0, s"page $i image must not be empty")
            // PNG magic bytes: 0x89 0x50 0x4E 0x47
            assert(bytes(0) == 0x89.toByte && bytes(1) == 0x50.toByte,
                s"page $i image must be a valid PNG (wrong magic bytes)")
        }
    }

    test("PageVisionTranscriber: produces one Markdown section per page") {
        val total    = PDFPageRenderer.pageCount(pdfPath)
        val markdown = PageVisionTranscriber.transcribe(
            totalPages  = total,
            renderBatch = (from, to) => PDFPageRenderer.renderBatch(pdfPath, from, to),
            llmProvider = StubVisionProvider(),
            traceId     = "test"
        )
        val sections = PageVisionTranscriber.splitPages(markdown)
            .getOrElse(fail("transcribed Markdown must carry canonical page markers"))
        assert(sections.length == total,
            s"expected $total sections (one per page), got ${sections.length}")
        assert(markdown.startsWith(PageVisionTranscriber.pageMarker(1)))
    }

    test("PageVisionTranscriber: transcribePages returns pages that transcribe joins unchanged") {        val total = PDFPageRenderer.pageCount(pdfPath)
        val pages = PageVisionTranscriber.transcribePages(
            totalPages  = total,
            renderBatch = (from, to) => PDFPageRenderer.renderBatch(pdfPath, from, to),
            llmProvider = StubVisionProvider(),
            traceId     = "test"
        )
        val joined = PageVisionTranscriber.transcribe(
            totalPages  = total,
            renderBatch = (from, to) => PDFPageRenderer.renderBatch(pdfPath, from, to),
            llmProvider = StubVisionProvider(),
            traceId     = "test"
        )
        assert(pages.size == total)
        assert(PageVisionTranscriber.joinPages(pages) == joined)
        assert(PageVisionTranscriber.splitPages(joined).contains(pages))
        assert(PageVisionTranscriber.transcribePages(0, (_, _) => Nil, StubVisionProvider(), "test").isEmpty)
        assert(PageVisionTranscriber.transcribe(0, (_, _) => Nil, StubVisionProvider(), "test") == "[No pages found in document]")
    }

    test("PageVisionTranscriber: reports per-page usage in page order") {
        val total = PDFPageRenderer.pageCount(pdfPath)
        val seen  = scala.collection.mutable.ArrayBuffer.empty[(Int, VisionResult)]
        val pages = PageVisionTranscriber.transcribePages(
            totalPages   = total,
            renderBatch  = (from, to) => PDFPageRenderer.renderBatch(pdfPath, from, to),
            llmProvider  = StubVisionProvider(),
            traceId      = "test",
            onPageResult = (page, result) => seen += (page -> result)
        )
        assert(pages.size == total)
        assert(seen.map(_._1).toList == (1 to total).toList,
            "usage callbacks must arrive once per page, in page order")
        assert(seen.forall(_._2.promptTokens == Some(10)))
        assert(seen.forall(_._2.completionTokens == Some(5)))
        assert(seen.forall(_._2.finishReason == Some("stop")))
    }

    test("PageVisionTranscriber: splitPages round-trips joined pages exactly") {
        val pages = List(
            "first page\n\nwith a paragraph break",
            "\nleading newline",
            "trailing newline\n",
            "a body with an ordinary\n\n---\n\nhorizontal rule",
            ""
        )
        val joined = PageVisionTranscriber.joinPages(pages)
        assert(PageVisionTranscriber.splitPages(joined).contains(pages))
        assert(PageVisionTranscriber.pageCount(joined) == pages.length)
    }

    test("PageVisionTranscriber: legacy separators and malformed markers have no page provenance") {
        val legacy = "first page" + PageVisionTranscriber.PageSeparator + "second page"
        assert(PageVisionTranscriber.splitPages(legacy).isEmpty)
        assert(PageVisionTranscriber.pageCount(legacy) == 0)
        assert(PageVisionTranscriber.splitPages("# hand-written\n\n---\n\ncontent").isEmpty)

        val malformedSequence = PageVisionTranscriber.joinPages(List("one", "two"))
            .replace(PageVisionTranscriber.pageMarker(2), PageVisionTranscriber.pageMarker(3))
        assert(PageVisionTranscriber.splitPages(malformedSequence).isEmpty)

        val leadingContent = "preface\n" + PageVisionTranscriber.joinPages(List("one"))
        assert(PageVisionTranscriber.splitPages(leadingContent).isEmpty)

        val collision = PageVisionTranscriber.joinPages(List(
            "transcribed text containing a literal marker line\n\n<!-- page 1 -->"
        ))
        assert(PageVisionTranscriber.splitPages(collision).isEmpty,
            "duplicate marker lines must fail closed rather than risk wrong attribution")
    }

    test("PageVisionTranscriber: pageBoundaries maps canonical markers to source lines") {
        val markdown = PageVisionTranscriber.joinPages(List("alpha\nbeta", "gamma"))
        assert(PageVisionTranscriber.pageBoundaries(markdown).contains(List(
            PageBoundary(1, 1, 5),
            PageBoundary(2, 6, 8)
        )))
        assert(PageVisionTranscriber.pageBoundaries("alpha\n\n---\n\nbeta").isEmpty)
    }

    test("PageVisionTranscriber: stubMarkdown returns one placeholder per page") {
        val images = PDFPageRenderer.renderToImages(pdfPath)
        val stub   = PageVisionTranscriber.stubMarkdown(images.size)
        val lines  = PageVisionTranscriber.splitPages(stub)
            .getOrElse(fail("stub Markdown must carry canonical page markers"))
        assert(lines.length == images.size)
        assert(lines.head.contains("vision enrichment skipped"))
    }
}
