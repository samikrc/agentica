package agentica.web.search

import java.nio.charset.StandardCharsets
import scala.util.control.NonFatal

/**
 *  Keyed SerpApi Google search adapter.
 *  SerpApi authenticates with an `api_key` query parameter, so active keys are explicitly redacted from diagnostics.
 *  @param endpoint  SerpApi search endpoint, injectable so tests can use a local server.
 */
class SerpApiSearchEngine(endpoint: String = SerpApiSearchEngine.DefaultEndpoint) extends SearchEngine
{
    override def name: String = WebSearchConfig.SerpApi
    override def access: SearchAccess = SearchAccess.Keyed

    override def isAvailable(config: WebSearchConfig): Boolean = config.keyFor(name).nonEmpty

    /**
     *  Reports whether a SerpApi error payload represents a successful but empty Google result page.
     *  @param fields  Parsed top-level response fields.
     *  @param error   Top-level SerpApi error message.
     *  @return        `true` when the response is a legitimate no-results response rather than an engine failure.
     */
    private def isSuccessfulEmptyResponse(fields: upickle.core.LinkedHashMap[String, ujson.Value], error: String): Boolean =
    {
        val state = fields.get("search_information").flatMap(_.objOpt)
            .flatMap(_.get("organic_results_state")).flatMap(_.strOpt).getOrElse("")
        val status = fields.get("search_metadata").flatMap(_.objOpt)
            .flatMap(_.get("status")).flatMap(_.strOpt).getOrElse("")
        status.equalsIgnoreCase("Success") &&
            (state.equalsIgnoreCase("Fully empty") || error.toLowerCase.contains("hasn't returned any results"))
    }

    /**
     *  Removes configured or URL-encoded API-key material from remote error text.
     *  @param text           Remote error text.
     *  @param configuredKey  Active SerpApi key when invoked through a live search.
     *  @return               Error text safe to retain in classified diagnostics.
     */
    private def redactKeyMaterial(text: String, configuredKey: Option[String]): String =
    {
        val withoutExactKey = configuredKey.filter(_.nonEmpty) match
        {
            case Some(key) => text.replace(key, "[redacted]")
            case None      => text
        }
        withoutExactKey.replaceAll("(?i)(api_key=)[^&\\s\"]+", "$1[redacted]")
    }

    /**
     *  Parses a SerpApi Google search JSON response.
     *  Organic results use `title`, direct `link`, and optional `snippet` fields.
     *  @param body           SerpApi response body.
     *  @param maxResults     Maximum results retained.
     *  @param configuredKey  Active key used only to redact echoed credentials from diagnostics.
     *  @return               Normalized ranked results, a legitimate empty result set, or a classified failure.
     */
    private[search] def parse(body: String, maxResults: Int, configuredKey: Option[String] = None): SearchEngineOutcome =
    {
        try
        {
            val root = ujson.read(body).obj
            val responseError = root.get("error").flatMap(_.strOpt).getOrElse("")
            if (responseError.nonEmpty && !isSuccessfulEmptyResponse(root, responseError)) {
                SearchEngineOutcome.Failed(SearchFailure(
                    engine = name,
                    kind = SearchFailureKind.Server,
                    message = SearchEngineSupport.cleanSnippet(s"SerpApi reported an error: ${redactKeyMaterial(responseError, configuredKey)}", 180)
                ))
            }
            else {
                val values = root.get("organic_results").flatMap(_.arrOpt).map(_.toList).getOrElse(Nil)
                val results = values.zipWithIndex.flatMap { case (value, index) =>
                    val fields = value.obj
                    val title = fields.get("title").flatMap(_.strOpt).getOrElse("")
                    val url = fields.get("link").flatMap(_.strOpt).getOrElse("")
                    val snippet = fields.get("snippet").flatMap(_.strOpt).getOrElse("")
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
        }
        catch
        {
            case NonFatal(error) => SearchEngineOutcome.Failed(SearchEngineSupport.malformed(name, error.getMessage))
        }
    }

    /**
     *  Executes a bounded SerpApi Google search request.
     *  The request intentionally omits the legacy `num` parameter because SerpApi no longer reliably supports it;
     *  result-count enforcement remains client-side.
     *  @param query       User query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration containing the SerpApi key.
     *  @return            Ranked results or a classified failure.
     */
    override def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome =
    {
        config.keyFor(name) match
        {
            case None => SearchEngineOutcome.Failed(SearchFailure(name, SearchFailureKind.Auth, "SerpApi API key is not configured"))
            case Some(apiKey) =>
                try
                {
                    val response = requests.get(
                        url = endpoint,
                        params = Map(
                            "engine" -> "google_light",
                            "q"      -> query,
                            "api_key" -> apiKey,
                            "output" -> "json"
                        ),
                        headers = Map(
                            "Accept"     -> "application/json",
                            "User-Agent" -> "Agentica/1.0"
                        ),
                        readTimeout = SerpApiSearchEngine.ReadTimeoutMs,
                        connectTimeout = SerpApiSearchEngine.ConnectTimeoutMs,
                        maxRedirects = 2,
                        check = false
                    )
                    val responseBody = new String(response.bytes, StandardCharsets.UTF_8)
                    if (response.statusCode != 200) {
                        SearchEngineOutcome.Failed(SearchEngineSupport.failureForStatus(name, response.statusCode, responseBody, keyed = true))
                    }
                    else parse(responseBody, maxResults, Some(apiKey))
                }
                catch
                {
                    case NonFatal(error) =>
                        val failure = SearchEngineSupport.failureForException(name, error)
                        SearchEngineOutcome.Failed(failure.copy(message = redactKeyMaterial(failure.message, Some(apiKey))))
                }
        }
    }
}

/** Constants for [[SerpApiSearchEngine]]. */
object SerpApiSearchEngine
{
    /** Production SerpApi search endpoint. */
    val DefaultEndpoint = "https://serpapi.com/search"
    /** Per-engine read timeout in milliseconds. */
    val ReadTimeoutMs = 6000
    /** Per-engine connect timeout in milliseconds. */
    val ConnectTimeoutMs = 2500
}
