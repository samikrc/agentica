package agentica.web.search

import net.ruippeixotog.scalascraper.browser.JsoupBrowser

import java.net.HttpCookie
import java.nio.charset.StandardCharsets
import scala.collection.concurrent.TrieMap
import scala.util.control.NonFatal

/**
 *  Keyless Mojeek search adapter.
 *  A persistent requests session is used because Mojeek is more sensitive to missing
 *  cookies and browser-like continuity than the other keyless endpoints.
 *  @param endpoint  Mojeek search endpoint, injectable so tests can use a local server.
 */
class MojeekEngine(endpoint: String = MojeekEngine.DefaultEndpoint) extends SearchEngine
{
    private val browser = JsoupBrowser()
    private val session = requests.Session(
        headers = SearchEngineSupport.KeylessHeaders,
        cookies = TrieMap.empty[String, HttpCookie],
        persistCookies = true
    )

    override def name: String = "mojeek"
    override def access: SearchAccess = SearchAccess.Keyless
    override def isAvailable(config: WebSearchConfig): Boolean = true

    /**
     *  Parses Mojeek HTML into normalized ranked results.
     *  @param body        HTML response body.
     *  @param maxResults  Maximum results retained.
     *  @return            Ranked results or a malformed/captcha failure.
     */
    private[search] def parse(body: String, maxResults: Int): SearchEngineOutcome =
    {
        if (SearchEngineSupport.looksLikeCaptcha(body)) {
            SearchEngineOutcome.Failed(SearchFailure(name, SearchFailureKind.Captcha, "Mojeek returned a challenge page"))
        }
        else
        {
            try
            {
                val document = browser.parseString(body)
                val rows = document.root.select("ul.results li, ul.results-standard li, ol.results-standard li").toList
                val results = rows.zipWithIndex.flatMap { case (row, index) =>
                    val link = row.select("h2 a, a.title").headOption
                    val snippet = row.select("p.s").headOption.orElse(row.select("p").headOption)
                    link.flatMap { element =>
                        val title = SearchEngineSupport.cleanText(element.text)
                        val outboundURL = row.select("a.ob").headOption
                            .flatMap(outbound => outbound.attrs.get("href"))
                            .map(_.trim)
                            .filter(_.nonEmpty)
                        val url = outboundURL.getOrElse(element.attrs.get("href").getOrElse(""))
                        if (title.nonEmpty && URLCanonicalizer.canonicalize(url).nonEmpty) {
                            Some(SearchResult(
                                title    = title,
                                url      = url,
                                snippet  = SearchEngineSupport.cleanSnippet(snippet.map(_.text).getOrElse("")),
                                engine   = name,
                                position = index + 1
                            ))
                        }
                        else None
                    }
                }

                val noResultsContainer = document.root.select(".result-col, div.no-results").toList.exists { element =>
                    SearchEngineSupport.cleanText(element.text).toLowerCase.startsWith("no pages found")
                }
                val noResultsMessage = document.root.select("h1, h2, p, div, span").toList.exists { element =>
                    SearchEngineSupport.cleanText(element.text).toLowerCase.startsWith("no pages found")
                }
                val recognizedNoResultsPage = noResultsContainer || noResultsMessage

                if (results.nonEmpty || recognizedNoResultsPage) SearchEngineOutcome.Results(results.take(maxResults))
                else {
                    SearchEngineOutcome.Failed(SearchEngineSupport.malformed(
                        name,
                        "Response did not match the recognized Mojeek results or no-results layout"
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
     *  Executes a bounded Mojeek search.
     *  @param query       User query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration snapshot, unused by this keyless engine.
     *  @return            Ranked results or a classified failure.
     */
    override def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome =
    {
        try
        {
            val response = session.get(
                url = endpoint,
                params = Map("q" -> query),
                readTimeout = MojeekEngine.ReadTimeoutMs,
                connectTimeout = MojeekEngine.ConnectTimeoutMs,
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

/** Constants for [[MojeekEngine]]. */
object MojeekEngine
{
    /** Production Mojeek search endpoint. */
    val DefaultEndpoint = "https://www.mojeek.com/search"
    /** Per-engine read timeout in milliseconds. */
    val ReadTimeoutMs = 5000
    /** Per-engine connect timeout in milliseconds. */
    val ConnectTimeoutMs = 2500
}
