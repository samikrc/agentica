package agentica.doc

import org.scalatest.funsuite.AnyFunSuite

/** Unit tests for shared page-anchor rendering. */
class PageAttributionTest extends AnyFunSuite
{
    private val markdown =
        """<!-- page 1 -->
          |
          |first page
          |
          |<!-- page 2 -->
          |
          |second page
          |
          |third line""".stripMargin

    test("full annotation replaces canonical markers with visible page anchors") {
        val annotated = PageAttribution.annotate(markdown, "downloads/report.pdf").get
        assert(annotated.contains("[Page 1 · cite as: (downloads/report.pdf, page 1)]"))
        assert(annotated.contains("[Page 2 · cite as: (downloads/report.pdf, page 2)]"))
        assert(!annotated.contains("<!-- page"))
    }

    test("ranged annotation adds a continuation marker when starting mid-page") {
        val annotated = PageAttribution.annotate(markdown, "report.pdf", Some((6, 7))).get
        assert(annotated.startsWith("(-- continued from page 2 · cite as: (report.pdf, page 2) --)"))
        assert(annotated.contains("second page"))
    }

    test("unpaginated Markdown has no attribution") {
        assert(PageAttribution.annotate("plain text", "report.pdf").isEmpty)
    }

    test("citation metadata names the canonical cached document") {
        assert(PageAttribution.metadata("downloads/report.pdf").exists {
            case ("cite_as", value) => value == "(downloads/report.pdf, page N)"
            case _                  => false
        })
    }
}
