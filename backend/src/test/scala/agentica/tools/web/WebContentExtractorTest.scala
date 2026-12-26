package agentica.tools.web

import org.scalatest.funsuite.AnyFunSuite

import java.net.URI
import java.nio.charset.StandardCharsets

/** Tests for passive HTML extraction and Unicode smuggling defenses. */
class WebContentExtractorTest extends AnyFunSuite
{
    test("drops hidden and invisible HTML payloads") {
        val html =
            """<html><body>
              |<p>Visible evidence.</p>
              |<p style="display: none">DISPLAY_NONE_PAYLOAD</p>
              |<p style="visibility:hidden">VISIBILITY_PAYLOAD</p>
              |<p hidden>HIDDEN_ATTRIBUTE_PAYLOAD</p>
              |<p style="opacity: 0">OPACITY_PAYLOAD</p>
              |<p style="text-indent: -9999px">OFFSCREEN_PAYLOAD</p>
              |<p>Visible\u200Bzero\u200Dwidth\u2060payload</p>
              |<p>Tag\uDB40\uDC41payload</p>
              |</body></html>""".stripMargin
        val extracted = extract(html)
        assert(extracted.text.contains("Visible evidence."))
        assert(!extracted.text.contains("DISPLAY_NONE_PAYLOAD"))
        assert(!extracted.text.contains("VISIBILITY_PAYLOAD"))
        assert(!extracted.text.contains("HIDDEN_ATTRIBUTE_PAYLOAD"))
        assert(!extracted.text.contains("OPACITY_PAYLOAD"))
        assert(!extracted.text.contains("OFFSCREEN_PAYLOAD"))
        assert(!extracted.text.contains("\u200B"))
        assert(!extracted.text.contains("\u200D"))
        assert(!extracted.text.contains("\u2060"))
        assert(!extracted.text.contains("\uDB40\uDC41"))
    }

    test("normalizes format characters in plain text") {
        val extracted = extract("before\u200Bafter\u2060done", "text/plain")
        assert(extracted.text == "beforeafterdone")
    }

    test("image bytes are not decoded as text") {
        val response = WebFetchResponse(
            finalUrl    = URI.create("https://example.com/image.png"),
            statusCode  = 200,
            contentType = "image/png",
            body        = Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        )
        val result = WebContentExtractor.extract(response)

        assert(result.isLeft)
        assert(result.left.toOption.get.message.contains("vision transcription"))
    }

    /**
     *  Runs extraction for one synthetic response.
     *  @param body         Response body.
     *  @param contentType  Response content type.
     *  @return             Extracted content.
     */
    private def extract(body: String, contentType: String = "text/html"): ExtractedWebContent =
    {
        val response = WebFetchResponse(
            finalUrl    = URI.create("https://example.com/page"),
            statusCode  = 200,
            contentType = contentType,
            body        = body.getBytes(StandardCharsets.UTF_8)
        )
        WebContentExtractor.extract(response).toOption.get
    }
}
