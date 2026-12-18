package agentica.web.search

import java.nio.charset.StandardCharsets
import scala.util.control.NonFatal

/**
 *  Keyed Brave Search API adapter.
 *  @param endpoint  Brave web-search endpoint, injectable so tests can use a local server.
 */
class BraveSearchEngine(endpoint: String = BraveSearchEngine.DefaultEndpoint) extends SearchEngine
{
    override def name: String = WebSearchConfig.Brave
    override def access: SearchAccess = SearchAccess.Keyed

    override def isAvailable(config: WebSearchConfig): Boolean = config.keyFor(name).nonEmpty

    /**
     *  Parses a Brave web-search JSON response.
     *  @param body        Brave response body.
     *  @param maxResults  Maximum results retained.
     *  @return            Normalized ranked results or a malformed-response failure.
     */
    private[search] def parse(body: String, maxResults: Int): SearchEngineOutcome =
    {
        try
        {
            val root = ujson.read(body).obj
            val values = root.get("web").flatMap(_.objOpt).flatMap(_.get("results")).flatMap(_.arrOpt).map(_.toList).getOrElse(Nil)
            val results = values.zipWithIndex.flatMap { case (value, index) =>
                val fields = value.obj
                val title = fields.get("title").flatMap(_.strOpt).getOrElse("")
                val url = fields.get("url").flatMap(_.strOpt).getOrElse("")
                val snippet = fields.get("description").orElse(fields.get("snippet")).flatMap(_.strOpt).getOrElse("")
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
     *  Executes a bounded Brave web-search request.
     *  @param query       User query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration containing the Brave key.
     *  @return            Ranked results or a classified failure.
     */
    override def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome =
    {
        config.keyFor(name) match
        {
            case None => SearchEngineOutcome.Failed(SearchFailure(name, SearchFailureKind.Auth, "Brave API key is not configured"))
            case Some(apiKey) =>
                try
                {
                    val response = requests.get(
                        url = endpoint,
                        params = Map("q" -> query, "count" -> maxResults.toString),
                        headers = Map(
                            "Accept"               -> "application/json",
                            "User-Agent"           -> "Agentica/1.0",
                            "X-Subscription-Token" -> apiKey
                        ),
                        readTimeout = BraveSearchEngine.ReadTimeoutMs,
                        connectTimeout = BraveSearchEngine.ConnectTimeoutMs,
                        maxRedirects = 2,
                        check = false
                    )
                    val responseBody = new String(response.bytes, StandardCharsets.UTF_8)
                    if (response.statusCode != 200) {
                        val failure =
                            if (response.statusCode == 422 && responseBody.contains("SUBSCRIPTION_TOKEN_INVALID")) {
                                SearchFailure(name, SearchFailureKind.Auth, "Brave API key was rejected (HTTP 422)", Some(422))
                            }
                            else SearchEngineSupport.failureForStatus(name, response.statusCode, responseBody, keyed = true)
                        SearchEngineOutcome.Failed(failure)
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

/** Constants for [[BraveSearchEngine]]. */
object BraveSearchEngine
{
    /** Production Brave web-search endpoint. */
    val DefaultEndpoint = "https://api.search.brave.com/res/v1/web/search"
    /** Per-engine read timeout in milliseconds. */
    val ReadTimeoutMs = 6000
    /** Per-engine connect timeout in milliseconds. */
    val ConnectTimeoutMs = 2500
}
