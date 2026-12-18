package agentica.web.search

import net.ruippeixotog.scalascraper.browser.JsoupBrowser

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import scala.collection.mutable.ListBuffer
import scala.util.control.NonFatal

/**
 *  Keyless DuckDuckGo Lite search adapter.
 *  The Lite result page is a table in which a link row is followed by an optional
 *  snippet row, so parsing intentionally walks rows in document order.
 *  @param endpoint  DuckDuckGo Lite endpoint, injectable so tests can use a local server.
 */
class DDGLiteEngine(endpoint: String = DDGLiteEngine.DefaultEndpoint) extends SearchEngine
{
    private val browser = JsoupBrowser()

    override def name: String = "duckduckgo"
    override def access: SearchAccess = SearchAccess.Keyless
    override def isAvailable(config: WebSearchConfig): Boolean = true

    /**
     *  Unwraps DuckDuckGo redirect URLs to their final target.
     *  @param rawURL  Href extracted from a result anchor.
     *  @return        Decoded target URL when this is a DuckDuckGo redirect, otherwise `rawURL`.
     */
    private[search] def unwrapRedirect(rawURL: String): String =
    {
        val value = rawURL.trim
        val isRedirect = value.startsWith("/l/?") || value.contains("duckduckgo.com/l/?")
        if (!isRedirect) value
        else
        {
            val marker = "uddg="
            val index = value.indexOf(marker)
            if (index < 0) value
            else
            {
                val encoded = value.substring(index + marker.length).takeWhile(_ != '&')
                try URLDecoder.decode(encoded, StandardCharsets.UTF_8)
                catch case _: Exception => value
            }
        }
    }

    /**
     *  Parses DuckDuckGo Lite HTML into normalized ranked results.
     *  @param body        HTML response body.
     *  @param maxResults  Maximum results retained.
     *  @return            Ranked results or a malformed/captcha failure.
     */
    private[search] def parse(body: String, maxResults: Int): SearchEngineOutcome =
    {
        if (SearchEngineSupport.looksLikeCaptcha(body)) {
            SearchEngineOutcome.Failed(SearchFailure(name, SearchFailureKind.Captcha, "DuckDuckGo returned a challenge page"))
        }
        else
        {
            try
            {
                val document = browser.parseString(body)
                val rows = document.root.select("tr").toList
                val results = ListBuffer.empty[SearchResult]
                var pending = Option.empty[(String, String)]

                def appendPending(snippet: String): Unit =
                {
                    pending.foreach { case (title, url) =>
                        if (title.nonEmpty && URLCanonicalizer.canonicalize(url).nonEmpty) {
                            results += SearchResult(
                                title    = title,
                                url      = url,
                                snippet  = SearchEngineSupport.cleanSnippet(snippet),
                                engine   = name,
                                position = results.size + 1
                            )
                        }
                    }
                    pending = None
                }

                rows.foreach { row =>
                    val link = row.select("a.result-link").headOption
                    if (link.nonEmpty) {
                        appendPending("")
                        val element = link.get
                        val title = SearchEngineSupport.cleanText(element.text)
                        val url = unwrapRedirect(element.attrs.get("href").getOrElse(""))
                        pending = Some((title, url))
                    }
                    else
                    {
                        val snippet = row.select("td.result-snippet").headOption
                        if (snippet.nonEmpty) appendPending(snippet.get.text)
                    }
                }
                appendPending("")

                val noResultsContainer = document.root.select(".no-results, .result-count").toList.nonEmpty
                val noResultsMessage = document.root.select("h1, td, div, span").toList.exists { element =>
                    val text = SearchEngineSupport.cleanText(element.text).toLowerCase
                    text == "no results." || text == "no more results." || text.startsWith("no results found")
                }
                val recognizedNoResultsPage = noResultsContainer || noResultsMessage

                if (results.nonEmpty || recognizedNoResultsPage) {
                    SearchEngineOutcome.Results(results.toList.take(maxResults))
                }
                else {
                    SearchEngineOutcome.Failed(SearchEngineSupport.malformed(
                        name,
                        "Response did not match the recognized DuckDuckGo Lite results or no-results layout"
                    ))
                }
            }
            catch
            {
                case NonFatal(error) => SearchEngineOutcome.Failed(SearchEngineSupport.malformed(name, error.getMessage))
            }
        }
    }

    /**
     *  Executes a bounded DuckDuckGo Lite search.
     *  @param query       User query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration snapshot, unused by this keyless engine.
     *  @return            Ranked results or a classified failure.
     */
    override def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome =
    {
        try
        {
            val response = requests.get(
                url = endpoint,
                params = Map("q" -> query),
                headers = SearchEngineSupport.KeylessHeaders,
                readTimeout = DDGLiteEngine.ReadTimeoutMs,
                connectTimeout = DDGLiteEngine.ConnectTimeoutMs,
                maxRedirects = 3,
                check = false
            )
            val responseBody = new String(response.bytes, StandardCharsets.UTF_8)
            if (response.statusCode != 200) {
                SearchEngineOutcome.Failed(SearchEngineSupport.failureForStatus(name, response.statusCode, responseBody, keyed = false))
            }
            else parse(responseBody, maxResults)
        }
        catch
        {
            case NonFatal(error) => SearchEngineOutcome.Failed(SearchEngineSupport.failureForException(name, error))
        }
    }
}

/** Constants for [[DDGLiteEngine]]. */
object DDGLiteEngine
{
    /** Production DuckDuckGo Lite endpoint. */
    val DefaultEndpoint = "https://lite.duckduckgo.com/lite/"
    /** Per-engine read timeout in milliseconds. */
    val ReadTimeoutMs = 5000
    /** Per-engine connect timeout in milliseconds. */
    val ConnectTimeoutMs = 2500
}
