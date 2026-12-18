package agentica.doc

import scala.collection.mutable.ListBuffer

/**
 *  Shared rendering of canonical page markers as model-visible citation anchors.
 */
object PageAttribution
{
    /**
     *  Renders a full or ranged view of paginated Markdown with visible page anchors.
     *  @param markdown      Full Markdown carrying canonical `<!-- page N -->` markers.
     *  @param citationPath  Canonical document name used in `cite as` anchors.
     *  @param lineRange     Optional 1-based inclusive line range.
     *  @return              Annotated text, or `None` when page provenance is not trustworthy.
     */
    def annotate(markdown: String, citationPath: String, lineRange: Option[(Int, Int)] = None): Option[String] =
    {
        PageVisionTranscriber.pageBoundaries(markdown).map { boundaries =>
            val lines = markdown.split("\n", -1).toIndexedSeq
            annotatePages(lines, lineRange, boundaries, citationPath)
        }
    }

    /**
     *  Builds copy-ready citation metadata for visible page anchors.
     *  @param citationPath  Canonical document name.
     *  @return              `cite_as` and `cite_note` metadata pairs.
     */
    def metadata(citationPath: String): List[(String, String)] =
        List(
            "cite_as"   -> s"($citationPath, page N)",
            "cite_note" -> "cite the original document, not the .md conversion"
        )

    /**
     *  Renders a full or ranged view of paginated Markdown.
     *  @param lines         Document lines.
     *  @param lineRange     Optional 1-based inclusive line range.
     *  @param boundaries    Page boundaries.
     *  @param citationPath  Canonical document name.
     *  @return              Annotated text.
     */
    private def annotatePages(
        lines: IndexedSeq[String],
        lineRange: Option[(Int, Int)],
        boundaries: List[PageBoundary],
        citationPath: String
    ): String =
    {
        if (lines.isEmpty) return ""
        val total = lines.length
        val start = lineRange.map(_._1).getOrElse(1)
        val end   = lineRange.map { case (_, e) => math.min(e, total) }.getOrElse(total)
        if (start > end) return ""

        val boundaryStarts = boundaries.map(boundary => boundary.startLine -> boundary.pageNumber).toMap
        val startsMidPage  = boundaries.exists(boundary => start > boundary.startLine && start <= boundary.endLine)
        val rendered       = ListBuffer.empty[String]
        if (startsMidPage)
        {
            val page = boundaries.find(boundary => start > boundary.startLine && start <= boundary.endLine).get.pageNumber
            rendered += s"(-- continued from page $page · cite as: ($citationPath, page $page) --)"
        }
        for (lineNo <- start to end)
        {
            boundaryStarts.get(lineNo) match
            {
                case Some(page) => rendered += s"[Page $page · cite as: ($citationPath, page $page)]"
                case None       => rendered += lines(lineNo - 1)
            }
        }
        rendered.mkString("\n")
    }
}
