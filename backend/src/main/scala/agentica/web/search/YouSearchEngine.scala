package agentica.web.search

import java.nio.charset.StandardCharsets
import scala.util.control.NonFatal

/**
 *  Keyed You.com Search API adapter.
 *  The undocumented keyless You.com endpoint is intentionally outside this first cut.
 *  @param endpoint  You.com search endpoint, injectable so tests can use a local server.
 */
class YouSearchEngine(endpoint: String = YouSearchEngine.DefaultEndpoint) extends SearchEngine
{
    override def name: String = WebSearchConfig.You
    override def access: SearchAccess = SearchAccess.Keyed

    override def isAvailable(config: WebSearchConfig): Boolean = config.keyFor(name).nonEmpty

    /**
     *  Parses a You.com search JSON response.
     *  @param body        You.com response body.
     *  @param maxResults  Maximum results retained.
     *  @return            Normalized ranked results or a malformed-response failure.
     */
    private[search] def parse(body: String, maxResults: Int): SearchEngineOutcome =
    {
        try
        {
            val root = ujson.read(body).obj
            val values = root.get("results").flatMap(_.objOpt).flatMap(_.get("web")).flatMap(_.arrOpt).map(_.toList).getOrElse(Nil)
            val results = values.zipWithIndex.flatMap { case (value, index) =>
                val fields = value.obj
                val title = fields.get("title").flatMap(_.strOpt).getOrElse("")
                val url = fields.get("url").flatMap(_.strOpt).getOrElse("")
                val snippets = fields.get("snippets").flatMap(_.arrOpt).map(_.toList.flatMap(_.strOpt).mkString(" ")).getOrElse("")
                val snippet = fields.get("description").flatMap(_.strOpt).filter(_.nonEmpty).getOrElse(snippets)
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
     *  Executes a bounded You.com search request.
     *  @param query       User query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration containing the You.com key.
     *  @return            Ranked results or a classified failure.
     */
    override def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome =
    {
        config.keyFor(name) match
        {
            case None => SearchEngineOutcome.Failed(SearchFailure(name, SearchFailureKind.Auth, "You.com API key is not configured"))
            case Some(apiKey) =>
                try
                {
                    val payload = ujson.Obj(
                        "query" -> query,
                        "count" -> maxResults
                    ).render()
                    val response = requests.post(
                        url = endpoint,
                        headers = Map(
                            "Accept"       -> "application/json",
                            "Content-Type" -> "application/json",
                            "X-API-Key"    -> apiKey,
                            "User-Agent"   -> "Agentica/1.0"
                        ),
                        data = payload,
                        readTimeout = YouSearchEngine.ReadTimeoutMs,
                        connectTimeout = YouSearchEngine.ConnectTimeoutMs,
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

/** Constants for [[YouSearchEngine]]. */
object YouSearchEngine
{
    /** Production You.com search endpoint. */
    val DefaultEndpoint = "https://ydc-index.io/v1/search"
    /** Per-engine read timeout in milliseconds. */
    val ReadTimeoutMs = 6000
    /** Per-engine connect timeout in milliseconds. */
    val ConnectTimeoutMs = 2500
}
