package agentica.web.search

import java.nio.charset.StandardCharsets
import scala.util.control.NonFatal

/**
 *  Keyed Tavily Search API adapter.
 *  @param endpoint  Tavily search endpoint, injectable so tests can use a local server.
 */
class TavilySearchEngine(endpoint: String = TavilySearchEngine.DefaultEndpoint) extends SearchEngine
{
    override def name: String = WebSearchConfig.Tavily
    override def access: SearchAccess = SearchAccess.Keyed

    override def isAvailable(config: WebSearchConfig): Boolean = config.keyFor(name).nonEmpty

    /**
     *  Parses a Tavily search JSON response.
     *  @param body        Tavily response body.
     *  @param maxResults  Maximum results retained.
     *  @return            Normalized ranked results or a malformed-response failure.
     */
    private[search] def parse(body: String, maxResults: Int): SearchEngineOutcome =
    {
        try
        {
            val root = ujson.read(body).obj
            val values = root.get("results").flatMap(_.arrOpt).map(_.toList).getOrElse(Nil)
            val results = values.zipWithIndex.flatMap { case (value, index) =>
                val fields = value.obj
                val title = fields.get("title").flatMap(_.strOpt).getOrElse("")
                val url = fields.get("url").flatMap(_.strOpt).getOrElse("")
                val snippet = fields.get("content").orElse(fields.get("snippet")).flatMap(_.strOpt).getOrElse("")
                if (title.nonEmpty && URLCanonicalizer.canonicalize(url).nonEmpty) {
                    Some(SearchResult(
                        title    = SearchEngineSupport.cleanText(title),
                        url      = url,
                        snippet  = SearchEngineSupport.cleanSnippet(snippet),
                        engine   = name,
                        position = index + 1
                    ))
                }
                else None
            }.take(maxResults)
            SearchEngineOutcome.Results(results)
        }
        catch
        {
            case NonFatal(error) => SearchEngineOutcome.Failed(SearchEngineSupport.malformed(name, error.getMessage))
        }
    }

    /**
     *  Executes a bounded Tavily search request.
     *  @param query       User query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration containing the Tavily key.
     *  @return            Ranked results or a classified failure.
     */
    override def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome =
        searchRequest(query, maxResults, config, None)

    /**
     *  Executes a Tavily search with its native hard domain filter.
     *  @param query       User query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration containing the Tavily key.
     *  @param domain      Normalized domain restriction.
     *  @return            Ranked results or a classified failure.
     */
    override def searchWithDomain(query: String, maxResults: Int, config: WebSearchConfig, domain: String): SearchEngineOutcome =
        searchRequest(query, maxResults, config, Some(domain))

    /**
     *  Runs one Tavily request with an optional native domain filter.
     *  @param query       User query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration containing the Tavily key.
     *  @param domain      Optional normalized domain restriction.
     *  @return            Ranked results or a classified failure.
     */
    private def searchRequest(
        query: String,
        maxResults: Int,
        config: WebSearchConfig,
        domain: Option[String]
    ): SearchEngineOutcome =
    {
        config.keyFor(name) match
        {
            case None => SearchEngineOutcome.Failed(SearchFailure(name, SearchFailureKind.Auth, "Tavily API key is not configured"))
            case Some(apiKey) =>
                try
                {
                    val payload = ujson.Obj(
                        "query"        -> query,
                        "max_results"  -> maxResults,
                        "search_depth" -> "basic",
                        "include_answer" -> false,
                        "include_raw_content" -> false
                    )
                    domain.foreach(value => payload("include_domains") = ujson.Arr(value))
                    val response = requests.post(
                        url = endpoint,
                        headers = Map(
                            "Accept"        -> "application/json",
                            "Content-Type"  -> "application/json",
                            "Authorization" -> s"Bearer $apiKey",
                            "User-Agent"    -> "Agentica/1.0"
                        ),
                        data = payload.render(),
                        readTimeout = TavilySearchEngine.ReadTimeoutMs,
                        connectTimeout = TavilySearchEngine.ConnectTimeoutMs,
                        maxRedirects = 2,
                        check = false
                    )
                    val responseBody = new String(response.bytes, StandardCharsets.UTF_8)
                    if (response.statusCode != 200) {
                        SearchEngineOutcome.Failed(SearchEngineSupport.failureForStatus(name, response.statusCode, responseBody, keyed = true))
                    }
                    else parse(responseBody, maxResults)
                }
                catch
                {
                    case NonFatal(error) => SearchEngineOutcome.Failed(SearchEngineSupport.failureForException(name, error))
                }
        }
    }
}

/** Constants for [[TavilySearchEngine]]. */
object TavilySearchEngine
{
    /** Production Tavily search endpoint. */
    val DefaultEndpoint = "https://api.tavily.com/search"
    /** Per-engine read timeout in milliseconds. */
    val ReadTimeoutMs = 6000
    /** Per-engine connect timeout in milliseconds. */
    val ConnectTimeoutMs = 2500
}
