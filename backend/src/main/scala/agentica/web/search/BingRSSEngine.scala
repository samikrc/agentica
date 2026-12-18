package agentica.web.search

import org.jsoup.Jsoup
import org.jsoup.parser.Parser

import java.nio.charset.StandardCharsets
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 *  Keyless Bing search adapter using Bing's RSS representation.
 *  XML is parsed with Jsoup's XML parser, which does not resolve external entities.
 *  @param endpoint  Bing search endpoint, injectable so tests can use a local server.
 */
class BingRSSEngine(endpoint: String = BingRSSEngine.DefaultEndpoint) extends SearchEngine
{
    override def name: String = "bing"
    override def access: SearchAccess = SearchAccess.Keyless
    override def isAvailable(config: WebSearchConfig): Boolean = true

    /**
     *  Parses a Bing RSS response into normalized ranked results.
     *  @param body        RSS response body.
     *  @param maxResults  Maximum results retained.
     *  @return            Ranked results or a malformed/captcha failure.
     */
    private[search] def parse(body: String, maxResults: Int): SearchEngineOutcome =
    {
        if (SearchEngineSupport.looksLikeCaptcha(body)) {
            SearchEngineOutcome.Failed(SearchFailure(name, SearchFailureKind.Captcha, "Bing returned a challenge page"))
        }
        else
        {
            try
            {
                val document = Jsoup.parse(body, "", Parser.xmlParser())
                val items = document.select("rss channel item").asScala.toList
                if (items.isEmpty && !body.toLowerCase.contains("<rss")) {
                    SearchEngineOutcome.Failed(SearchEngineSupport.malformed(name, "Response is not Bing RSS"))
                }
                else
                {
                    val results = items.zipWithIndex.flatMap { case (item, index) =>
                        val title   = SearchEngineSupport.cleanText(item.selectFirst("title") match
                        {
                            case null => ""
                            case node => node.text()
                        })
                        val url     = SearchEngineSupport.cleanText(item.selectFirst("link") match
                        {
                            case null => ""
                            case node => node.text()
                        })
                        val snippet = SearchEngineSupport.cleanSnippet(item.selectFirst("description") match
                        {
                            case null => ""
                            case node => node.text()
                        })
                        if (title.nonEmpty && url.nonEmpty) {
                            Some(SearchResult(title, url, snippet, name, index + 1))
                        }
                        else None
                    }.take(maxResults)
                    SearchEngineOutcome.Results(results)
                }
            }
            catch
            {
                case NonFatal(error) => SearchEngineOutcome.Failed(SearchEngineSupport.malformed(name, error.getMessage))
            }
        }
    }

    /**
     *  Executes a bounded Bing RSS search.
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
                params = Map("q" -> query, "format" -> "rss"),
                headers = SearchEngineSupport.KeylessHeaders,
                readTimeout = BingRSSEngine.ReadTimeoutMs,
                connectTimeout = BingRSSEngine.ConnectTimeoutMs,
                maxRedirects = 3,
                check = false
            )
            val body = new String(response.bytes, StandardCharsets.UTF_8)
            if (response.statusCode != 200) {
                SearchEngineOutcome.Failed(SearchEngineSupport.failureForStatus(name, response.statusCode, body, keyed = false))
            }
            else parse(body, maxResults)
        }
        catch
        {
            case NonFatal(error) => SearchEngineOutcome.Failed(SearchEngineSupport.failureForException(name, error))
        }
    }
}

/** Constants for [[BingRSSEngine]]. */
object BingRSSEngine
{
    /** Production Bing search endpoint. */
    val DefaultEndpoint = "https://www.bing.com/search"
    /** Per-engine read timeout in milliseconds. */
    val ReadTimeoutMs = 5000
    /** Per-engine connect timeout in milliseconds. */
    val ConnectTimeoutMs = 2500
}
