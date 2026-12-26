package agentica.tools.web

import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}

import java.nio.charset.{Charset, StandardCharsets}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 *  Readable text extracted from one fetched non-document resource.
 *  @param title  Page title.
 *  @param text   Extracted readable text.
 */
case class ExtractedWebContent(title: String, text: String)

/**
 *  Converts fetched HTML, text, JSON, or XML bytes into readable text.
 *  PDF/DOCX/PPTX/image responses are routed through `RemoteDocumentIngestion`.
 */
object WebContentExtractor
{
    /** Elements removed before HTML text extraction. */
    private val RemovedTags =
        "script,style,noscript,svg,canvas,iframe,form,nav,footer,header,aside,button"

    /** Block-level elements rendered as readable sections. */
    private val BlockSelector = "h1,h2,h3,h4,h5,h6,p,li,pre,blockquote,table"

    /** Parent tags whose nested block elements are rendered by their container. */
    private val ContainerTags = Set("li", "td", "th", "blockquote", "table")

    /** Inline styles that hide content without JavaScript or CSS computation. */
    private val HiddenStyle =
        "(?i)(display\\s*:\\s*none|visibility\\s*:\\s*hidden|opacity\\s*:\\s*0(?:\\.0*)?\\s*(?:!important)?\\s*(?:;|$)|text-indent\\s*:\\s*-\\d{3,}px|left\\s*:\\s*-\\d{3,}px|top\\s*:\\s*-\\d{3,}px)".r

    /**
     *  Extracts readable content from one fetched response.
     *  @param response  Bounded HTTP response.
     *  @return          Extracted content or a safe failure.
     */
    def extract(response: WebFetchResponse): Either[WebFetchFailure, ExtractedWebContent] =
    {
        try
        {
            mediaType(response.contentType) match
            {
                case value if value.startsWith("image/") =>
                    Left(WebFetchFailure("Image responses require vision transcription and cannot be decoded as text"))
                case "text/html" | "application/xhtml+xml" =>
                    val html = new String(response.body, charsetFor(response.contentType))
                    val document = Jsoup.parse(html, response.finalUrl.toString)
                    Right(ExtractedWebContent(
                        title = Option(document.title()).map(_.trim).filter(_.nonEmpty).getOrElse(hostTitle(response)),
                        text  = htmlToText(document)
                    ))
                case _ =>
                    Right(ExtractedWebContent(
                        title = hostTitle(response),
                        text  = normalize(new String(response.body, charsetFor(response.contentType)))
                    ))
            }
        }
        catch
        {
            case NonFatal(error) =>
                val message = Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(180)
                Left(WebFetchFailure(s"Content extraction failed: $message"))
        }
    }

    /**
     *  Extracts the lower-case media type from a content-type header.
     *  @param contentType  Response content type, optionally including parameters.
     *  @return             Media type without parameters.
     */
    private def mediaType(contentType: String): String =
        Option(contentType).getOrElse("").split(";").headOption.getOrElse("").trim.toLowerCase

    /**
     *  Chooses a response charset, defaulting to UTF-8.
     *  @param contentType  Response content type, optionally including `charset=`.
     *  @return             Selected charset.
     */
    private def charsetFor(contentType: String): Charset =
    {
        val charset = contentType.split(";").drop(1).map(_.trim).collectFirst {
            case value if value.toLowerCase.startsWith("charset=") =>
                value.drop("charset=".length).replace("\"", "").trim
        }
        charset.flatMap(name => try Some(Charset.forName(name)) catch case NonFatal(_) => None)
            .getOrElse(StandardCharsets.UTF_8)
    }

    /**
     *  Builds a fallback title from the final URL host.
     *  @param response  Fetched response.
     *  @return         Hostname title.
     */
    private def hostTitle(response: WebFetchResponse): String =
        Option(response.finalUrl.getHost).filter(_.nonEmpty).getOrElse("Fetched page")

    /**
     *  Renders cleaned HTML into a compact Markdown-like text document.
     *  @param document  Parsed HTML document.
     *  @return          Readable text.
     */
    private def htmlToText(document: Document): String =
    {
        val body = Option(document.body()).getOrElse(document)
        body.select(RemovedTags).remove()
        removeHiddenElements(body)
        val blocks = body.select(BlockSelector).asScala.toList
            .filterNot(element => element.parents().asScala.exists(parent => ContainerTags.contains(parent.tagName())))
            .flatMap(renderBlock)
            .filter(_.nonEmpty)
        val rendered = if (blocks.nonEmpty) blocks.mkString("\n\n") else body.text()
        normalize(rendered)
    }

    /**
     *  Removes elements hidden by attributes or common inline styles.
     *  Jsoup does not compute CSS, so this only covers static HTML declarations.
     *  @param body  Parsed body element.
     */
    private def removeHiddenElements(body: Element): Unit =
    {
        body.select("[hidden], [style], input[type=hidden]").asScala.toList.foreach { element =>
            if (element.hasAttr("hidden") || HiddenStyle.findFirstIn(element.attr("style")).nonEmpty) {
                element.remove()
            }
        }
    }

    /**
     *  Renders one block-level HTML element.
     *  @param element  HTML element.
     *  @return         Markdown-like lines, if the element has text.
     */
    private def renderBlock(element: Element): Option[String] =
    {
        val tag = element.tagName().toLowerCase
        val text = element.text().trim
        if (text.isEmpty) None
        else
        {
            tag match
            {
                case "h1" => Some(s"# $text")
                case "h2" => Some(s"## $text")
                case "h3" => Some(s"### $text")
                case "h4" | "h5" | "h6" => Some(s"#### $text")
                case "li" => Some(s"- $text")
                case "pre" => Some("```\n" + element.wholeText().trim + "\n```")
                case "blockquote" => Some(text.linesIterator.map(line => s"> $line").mkString("\n"))
                case "table" => renderTable(element)
                case _ => Some(text)
            }
        }
    }

    /**
     *  Renders an HTML table as pipe-separated rows.
     *  @param table  Table element.
     *  @return       Table text, when it has cells.
     */
    private def renderTable(table: Element): Option[String] =
    {
        val rows = table.select("tr").asScala.toList.flatMap { row =>
            val cells = row.select("th,td").asScala.toList.map(_.text().trim.replace("|", "\\|"))
            if (cells.isEmpty) None else Some(cells)
        }
        if (rows.isEmpty) None
        else
        {
            val width = rows.map(_.size).max
            val normalized = rows.map(row => row.padTo(width, ""))
            val header = normalized.head
            val separator = List.fill(width)("---")
            val lines = header +: separator +: normalized.tail
            Some(lines.map(row => "| " + row.mkString(" | ") + " |").mkString("\n"))
        }
    }

    /**
     *  Normalizes whitespace while preserving paragraph breaks.
     *  @param text  Raw extracted text.
     *  @return      Cleaned text.
     */
    private def normalize(text: String): String =
        Option(text).getOrElse("")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replaceAll("[\\p{Cntrl}&&[^\\n\\t]]+", " ")
            .replaceAll("\\p{Cf}+", "")
            .replaceAll("[ \\t]+\\n", "\n")
            .replaceAll("\\n{3,}", "\n\n")
            .trim
}
