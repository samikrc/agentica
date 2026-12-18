package agentica.web.search

/** Which execution path was validated by a web-search settings probe. */
enum WebSearchProbeMode
{
    case Keyed
    case Keyless
}

/** Result of a strict web-search settings validation probe. */
enum WebSearchProbeResult
{
    /** The draft configuration itself is inconsistent, so no network probe was meaningful. */
    case ConfigurationError(message: String)

    /** A network probe completed using the indicated execution path. */
    case Completed(mode: WebSearchProbeMode, response: SearchResponse)
}

/**
 *  Strict pre-save validator for web-search settings.
 *
 *  Unlike normal runtime search, keyed validation intentionally disables keyless
 *  fallback: when the user configured a key, a failed keyed call must fail the
 *  validation instead of being masked by successful anonymous search. Keyless
 *  fan-out is probed only when no keyed engine is part of the effective configuration.
 *
 *  @param keylessEngines      Keyless engines used when validating keyless-only configuration.
 *  @param keyedEngines        Keyed engines eligible for strict credential validation.
 *  @param perEngineTimeoutMs  Maximum wall-clock time allowed for each probe attempt.
 *  @param overallTimeoutMs    Maximum wall-clock time allowed for keyless fan-out.
 */
class WebSearchProbe(
    keylessEngines: List[SearchEngine] = SearchCoordinator.defaultKeylessEngines,
    keyedEngines: List[SearchEngine] = SearchCoordinator.defaultKeyedEngines,
    perEngineTimeoutMs: Long = 8000L,
    overallTimeoutMs: Long = 9000L
)
{
    /**
     *  Validates the effective web-search execution path without keyed-to-keyless masking.
     *  @param query       Fixed safe probe query supplied by the caller.
     *  @param maxResults  Maximum probe results requested.
     *  @param config      Draft web-search configuration.
     *  @return            Completed keyed/keyless probe or a configuration error.
     */
    def probe(query: String, maxResults: Int, config: WebSearchConfig): WebSearchProbeResult =
    {
        val selected = Option(config.selectedEngine)
            .map(_.trim.toLowerCase(java.util.Locale.ROOT))
            .filter(_.nonEmpty)
            .getOrElse(WebSearchConfig.Auto)
        val knownProviders = WebSearchConfig.KeyedPriority.toSet

        if (!knownProviders.contains(selected) && selected != WebSearchConfig.Auto) {
            WebSearchProbeResult.ConfigurationError(
                s"Selected web-search engine '$selected' is not recognized; choose auto or one of: ${WebSearchConfig.KeyedPriority.mkString(", ")}"
            )
        }
        else if (selected != WebSearchConfig.Auto && config.keyFor(selected).isEmpty) {
            WebSearchProbeResult.ConfigurationError(
                s"Selected web-search engine '$selected' has no API key; enter a key or choose auto"
            )
        }
        else if (selected != WebSearchConfig.Auto || config.hasKeyedEngine) {
            val strictCoordinator = new SearchCoordinator(
                keylessEngines = Nil,
                keyedEngines = keyedEngines,
                perEngineTimeoutMs = perEngineTimeoutMs,
                overallTimeoutMs = overallTimeoutMs
            )
            val response = strictCoordinator.search(query, maxResults, config)
            if (response.attempts.exists(_.access == SearchAccess.Keyed)) {
                WebSearchProbeResult.Completed(WebSearchProbeMode.Keyed, response)
            }
            else
            {
                WebSearchProbeResult.ConfigurationError(
                    response.fallbackReason.getOrElse("No keyed web-search engine could be selected")
                )
            }
        }
        else
        {
            val keylessCoordinator = new SearchCoordinator(
                keylessEngines = keylessEngines,
                keyedEngines = Nil,
                perEngineTimeoutMs = perEngineTimeoutMs,
                overallTimeoutMs = overallTimeoutMs
            )
            WebSearchProbeResult.Completed(
                WebSearchProbeMode.Keyless,
                keylessCoordinator.search(query, maxResults, config)
            )
        }
    }
}
