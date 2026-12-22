package agentica.web.search

import org.jsoup.Jsoup

/** Common contract implemented by every keyless or keyed web-search engine. */
trait SearchEngine
{
    /**
     *  Stable lower-case engine name used in diagnostics and configuration.
     *  @return  Engine identifier.
     */
    def name: String

    /**
     *  Whether this engine is anonymous/keyless or requires an API key.
     *  @return  Engine access mode.
     */
    def access: SearchAccess

    /**
     *  Whether this engine can honor an external domain restriction.
     *  @return  `true` when domain-restricted search is supported.
     */
    def supportsDomain: Boolean = true

    /**
     *  Reports whether static configuration permits this engine to be attempted.
     *  Runtime circuit-breaker health is checked separately by [[SearchCoordinator]].
     *  @param config  Immutable web-search configuration snapshot.
     *  @return        `true` when required configuration, such as an API key, is present.
     */
    def isAvailable(config: WebSearchConfig): Boolean

    /**
     *  Executes one bounded search request and normalizes the response.
     *  Implementations must absorb network and parse failures into [[SearchEngineOutcome.Failed]]
     *  rather than throwing them across the tool boundary.
     *  @param query       Non-empty user query.
     *  @param maxResults  Maximum number of results requested by the caller.
     *  @param config      Immutable web-search configuration snapshot.
     *  @return            Normalized results or a classified failure.
     */
    def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome

    /**
     *  Executes a search constrained to one domain.
     *  The default appends a `site:` operator; engines with a native domain filter override this.
     *  @param query       Non-empty user query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Immutable web-search configuration snapshot.
     *  @param domain      Normalized domain restriction.
     *  @return            Normalized results or a classified failure.
     */
    def searchWithDomain(query: String, maxResults: Int, config: WebSearchConfig, domain: String): SearchEngineOutcome =
        search(SearchDomain.restrictQuery(query, domain), maxResults, config)
}

/** Shared HTTP-classification and text-normalization helpers for search engines. */
private[search] object SearchEngineSupport
{
    /** Browser-like headers used for anonymous keyless HTML/RSS endpoints. */
    val KeylessHeaders: Map[String, String] = Map(
        "User-Agent"      -> "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36",
        "Accept"          -> "text/html,application/xhtml+xml,application/xml;q=0.9,application/rss+xml;q=0.8,*/*;q=0.7",
        "Accept-Language" -> "en-US,en;q=0.9"
    )

    /** JSON headers used by keyed search APIs. */
    val JSONHeaders: Map[String, String] = Map(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/json",
        "User-Agent"   -> "Agentica/1.0"
    )

    /** Maximum snippet length retained in normalized results. */
    val MaxSnippetLength = 500

    /**
     *  Collapses whitespace and strips control characters from extracted text.
     *  @param text  Raw text extracted from HTML, XML, or JSON.
     *  @return      Single-line normalized text.
     */
    def cleanText(text: String): String =
        Jsoup.parse(Option(text).getOrElse("")).text()
            .replaceAll("[\\p{Cntrl}&&[^\t]]+", " ")
            .replaceAll("\\s+", " ")
            .trim

    /**
     *  Bounds a snippet so a full result list cannot consume the response-body budget.
     *  @param text       Raw snippet text.
     *  @param maxLength  Maximum number of characters retained.
     *  @return           Cleaned snippet no longer than `maxLength` characters.
     */
    def cleanSnippet(text: String, maxLength: Int = MaxSnippetLength): String =
    {
        val cleaned = cleanText(text)
        if (cleaned.length <= maxLength) cleaned
        else cleaned.take(maxLength).trim.stripSuffix("…") + "…"
    }

    /**
     *  Detects common anti-bot challenge language or markup in a response body.
     *  @param body  Response body; only the first 20,000 characters are inspected.
     *  @return      `true` when the response appears to be a captcha or challenge page.
     */
    def looksLikeCaptcha(body: String): Boolean =
    {
        val lowered = Option(body).getOrElse("").take(20_000).toLowerCase
        val hasChallengeForm = lowered.contains("id=\"challenge-form\"") || lowered.contains("id='challenge-form'")
        val duckDuckGoChallenge =
            (hasChallengeForm && lowered.contains("anomaly.js")) ||
                lowered.contains("class=\"anomaly-modal") ||
                lowered.contains("class='anomaly-modal") ||
                (lowered.contains("bots use duckduckgo") && lowered.contains("select all squares containing"))
        val mojeekChallenge =
            lowered.contains("javascript is required to complete this challenge") ||
                lowered.contains("your network appears to be sending automated queries")

        lowered.contains("captcha") ||
            lowered.contains("are you a robot") ||
            lowered.contains("verify you are human") ||
            lowered.contains("challenge-platform") ||
            lowered.contains("unusual traffic") ||
            duckDuckGoChallenge ||
            mojeekChallenge
    }

    /**
     *  Classifies a non-success HTTP status without exposing response secrets.
     *  @param engine     Engine name for diagnostics.
     *  @param statusCode HTTP status returned by the remote endpoint.
     *  @param body       Response body used only for challenge detection.
     *  @param keyed      Whether the endpoint is a keyed API.
     *  @return           Safe classified failure.
     */
    def failureForStatus(engine: String, statusCode: Int, body: String, keyed: Boolean): SearchFailure =
    {
        val kind =
            if (statusCode == 429) SearchFailureKind.RateLimited
            else if (looksLikeCaptcha(body)) SearchFailureKind.Captcha
            else if (keyed && (statusCode == 401 || statusCode == 403)) SearchFailureKind.Auth
            else if (statusCode == 401 || statusCode == 403) SearchFailureKind.Refused
            else if (statusCode >= 500) SearchFailureKind.Server
            else SearchFailureKind.Server
        SearchFailure(engine, kind, s"HTTP $statusCode", Some(statusCode))
    }

    /**
     *  Classifies a non-fatal client-side exception.
     *  @param engine  Engine name for diagnostics.
     *  @param error   Exception thrown by the HTTP client or parser.
     *  @return        Safe classified failure containing no secret material.
     */
    def failureForException(engine: String, error: Throwable): SearchFailure =
    {
        def isTimeout(error: Throwable): Boolean =
            error match
            {
                case _: java.net.http.HttpTimeoutException => true
                case _: java.net.SocketTimeoutException    => true
                case other if other != null =>
                    other.getClass.getSimpleName.toLowerCase.contains("timeout") ||
                        Option(other.getCause).exists(isTimeout)
                case _ => false
            }

        val kind =
            if (isTimeout(error)) SearchFailureKind.Timeout
            else SearchFailureKind.Network
        val rawMessage = Option(error.getMessage).getOrElse(error.getClass.getSimpleName)
        SearchFailure(engine, kind, cleanSnippet(rawMessage, 180))
    }

    /**
     *  Builds a malformed-response failure.
     *  @param engine   Engine name for diagnostics.
     *  @param message  Short parser diagnostic.
     *  @return         Classified malformed-response failure.
     */
    def malformed(engine: String, message: String): SearchFailure =
        SearchFailure(engine, SearchFailureKind.Malformed, cleanSnippet(message, 180))
}
