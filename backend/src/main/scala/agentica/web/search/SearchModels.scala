package agentica.web.search

/** Identifies whether a search engine can be called anonymously or requires an API key. */
enum SearchAccess
{
    case Keyless
    case Keyed
}

/** Coarse, safe-to-display failure categories for remote search engines. */
enum SearchFailureKind
{
    case Timeout
    case RateLimited
    case Auth
    case Refused
    case Captcha
    case Malformed
    case Server
    case Network
    case CircuitOpen
}

/**
 *  A normalized search hit produced by any keyless or keyed search engine.
 *  @param title     Display title supplied by the engine.
 *  @param url       Result URL supplied by the engine before fusion canonicalization.
 *  @param snippet   Short textual excerpt supplied by the engine.
 *  @param engine    Name of the engine that supplied this hit.
 *  @param position  One-based rank within that engine before reciprocal-rank fusion.
 */
case class SearchResult(
    title: String,
    url: String,
    snippet: String,
    engine: String,
    position: Int
)

/**
 *  A classified engine failure that is safe to report in diagnostics.
 *  The message must never contain API keys or authorization headers.
 *  @param engine      Name of the engine that failed.
 *  @param kind        Coarse failure classification.
 *  @param message     Short human-readable diagnostic message.
 *  @param statusCode  Optional HTTP status associated with the failure.
 */
case class SearchFailure(
    engine: String,
    kind: SearchFailureKind,
    message: String,
    statusCode: Option[Int] = None
)

/** Result of one search-engine invocation. */
enum SearchEngineOutcome
{
    /**
     *  Successful engine response. An empty result list is still success and means
     *  the engine honestly found no hits.
     */
    case Results(results: List[SearchResult])

    /** Engine invocation failed before producing trustworthy results. */
    case Failed(error: SearchFailure)
}

/**
 *  Diagnostic record for one attempted engine invocation.
 *  @param engine     Engine name.
 *  @param access     Whether the engine is keyless or keyed.
 *  @param outcome    Successful or failed invocation outcome.
 *  @param latencyMs  Wall-clock latency of the invocation in milliseconds.
 */
case class SearchAttempt(
    engine: String,
    access: SearchAccess,
    outcome: SearchEngineOutcome,
    latencyMs: Long
)

/**
 *  Final response produced by [[SearchCoordinator]].
 *  @param query           Query submitted to the coordinator.
 *  @param results         Fused, deduplicated, normalized results.
 *  @param attempts        Per-engine diagnostics in completion order.
 *  @param servingEngine   Engine or aggregate tier that produced `results`, when successful.
 *  @param fallbackReason  Human-readable reason a preferred keyed engine was not used.
 */
case class SearchResponse(
    query: String,
    results: List[SearchResult],
    attempts: List[SearchAttempt],
    servingEngine: Option[String],
    fallbackReason: Option[String] = None
)

/**
 *  Immutable web-search configuration snapshot carried through the agent runtime.
 *  API-key fields are already resolved from settings and environment fallbacks.
 *  @param selectedEngine  User-selected keyed engine, or `auto`.
 *  @param braveAPIKey     Brave API key, or an empty string.
 *  @param tavilyAPIKey    Tavily API key, or an empty string.
 *  @param youAPIKey       You.com API key, or an empty string.
 *  @param serpAPIKey      SerpApi API key, or an empty string.
 */
case class WebSearchConfig(
    selectedEngine: String = WebSearchConfig.Auto,
    braveAPIKey: String = "",
    tavilyAPIKey: String = "",
    youAPIKey: String = "",
    serpAPIKey: String = ""
)
{
    /**
     *  Returns the configured key for a keyed engine when present.
     *  @param engine  Keyed engine name such as `brave`, `tavily`, `you`, or `serpapi`.
     *  @return        Non-blank API key for the engine.
     */
    def keyFor(engine: String): Option[String] =
    {
        val key = engine.trim.toLowerCase match
        {
            case WebSearchConfig.Brave   => braveAPIKey
            case WebSearchConfig.Tavily  => tavilyAPIKey
            case WebSearchConfig.You     => youAPIKey
            case WebSearchConfig.SerpApi => serpAPIKey
            case _                       => ""
        }
        Option(key.trim).filter(_.nonEmpty)
    }

    /**
     *  Reports whether any keyed engine has usable credentials.
     *  @return  `true` when Brave, Tavily, You.com, or SerpApi has a non-blank key.
     */
    def hasKeyedEngine: Boolean =
        WebSearchConfig.KeyedPriority.exists(engine => keyFor(engine).nonEmpty)
}

/** Constructors and constants for [[WebSearchConfig]]. */
object WebSearchConfig
{
    /** Automatic keyed-engine selection. */
    val Auto = "auto"
    /** Brave keyed-engine identifier. */
    val Brave = "brave"
    /** Tavily keyed-engine identifier. */
    val Tavily = "tavily"
    /** You.com keyed-engine identifier. */
    val You = "you"
    /** SerpApi keyed-engine identifier. */
    val SerpApi = "serpapi"

    /** Keyed engines in automatic selection order. */
    val KeyedPriority: List[String] = List(Brave, Tavily, You, SerpApi)

    /**
     *  Builds a configuration snapshot from persisted settings plus environment fallbacks.
     *  @param selectedEngine  Persisted keyed-engine selection.
     *  @param braveAPIKey     Persisted Brave key, if any.
     *  @param tavilyAPIKey    Persisted Tavily key, if any.
     *  @param youAPIKey       Persisted You.com key, if any.
     *  @param serpAPIKey      Persisted SerpApi key, if any.
     *  @param env             Environment lookup function, injectable for tests.
     *  @return                Configuration with settings values taking precedence over environment variables.
     */
    def fromSettings(
        selectedEngine: String,
        braveAPIKey: String,
        tavilyAPIKey: String,
        youAPIKey: String,
        serpAPIKey: String = "",
        env: String => Option[String] = sys.env.get
    ): WebSearchConfig =
    {
        def resolve(settingValue: String, envNames: String*): String =
        {
            val setting = settingValue.trim
            if (setting.nonEmpty) setting
            else envNames.to(LazyList)
                .flatMap(name => env(name))
                .map(_.trim)
                .find(_.nonEmpty)
                .getOrElse("")
        }

        WebSearchConfig(
            selectedEngine = Option(selectedEngine).map(_.trim).filter(_.nonEmpty).getOrElse(Auto),
            braveAPIKey    = resolve(braveAPIKey, "BRAVE_API_KEY"),
            tavilyAPIKey   = resolve(tavilyAPIKey, "TAVILY_API_KEY"),
            youAPIKey      = resolve(youAPIKey, "YDC_API_KEY", "YOU_API_KEY"),
            serpAPIKey     = resolve(serpAPIKey, "SERPAPI_KEY", "SERPAPI_API_KEY")
        )
    }
}
