package agentica.web.search

import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicInteger

/** Unit tests for strict pre-save web-search validation. */
class WebSearchProbeTest extends AnyFunSuite
{

    private class FakeEngine(
        override val name: String,
        override val access: SearchAccess,
        outcome: SearchEngineOutcome
    ) extends SearchEngine
    {
        val calls = new AtomicInteger(0)

        override def isAvailable(config: WebSearchConfig): Boolean =
            if (access == SearchAccess.Keyed) config.keyFor(name).nonEmpty else true

        override def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome =
        {
            calls.incrementAndGet()
            outcome
        }
    }

    /**
     *  Builds one successful result fixture.
     *  @param engine  Supplying engine name.
     *  @return        Successful single-result outcome.
     */
    private def success(engine: String): SearchEngineOutcome =
    {
        val result = SearchResult("Example", "https://example.com/", "snippet", engine, 1)
        SearchEngineOutcome.Results(List(result))
    }

    /**
     *  Builds one classified failure fixture.
     *  @param engine  Failing engine name.
     *  @param kind    Failure classification.
     *  @return        Failed outcome.
     */
    private def failure(engine: String, kind: SearchFailureKind): SearchEngineOutcome =
        SearchEngineOutcome.Failed(SearchFailure(engine, kind, "simulated failure"))

    test("auto with a configured key strictly probes only the selected keyed engine") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, success("brave"))
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, success("alpha"))
        val probe = new WebSearchProbe(
            keylessEngines = List(keyless),
            keyedEngines = List(brave),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 1000
        )

        probe.probe("Scala programming language", 3, WebSearchConfig(braveAPIKey = "secret")) match
        {
            case WebSearchProbeResult.Completed(mode, response) =>
                assert(mode == WebSearchProbeMode.Keyed)
                assert(response.servingEngine.contains("brave"))
                assert(brave.calls.get() == 1)
                assert(keyless.calls.get() == 0)
            case WebSearchProbeResult.ConfigurationError(message) => fail(s"Unexpected configuration error: $message")
        }
    }

    test("explicit provider validation uses that provider rather than automatic priority") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, success("brave"))
        val tavily = new FakeEngine("tavily", SearchAccess.Keyed, success("tavily"))
        val probe = new WebSearchProbe(
            keylessEngines = Nil,
            keyedEngines = List(brave, tavily),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 1000
        )
        val config = WebSearchConfig(
            selectedEngine = "tavily",
            braveAPIKey = "brave-secret",
            tavilyAPIKey = "tavily-secret"
        )

        probe.probe("Scala programming language", 3, config) match
        {
            case WebSearchProbeResult.Completed(mode, response) =>
                assert(mode == WebSearchProbeMode.Keyed)
                assert(response.servingEngine.contains("tavily"))
                assert(brave.calls.get() == 0)
                assert(tavily.calls.get() == 1)
            case WebSearchProbeResult.ConfigurationError(message) => fail(s"Unexpected configuration error: $message")
        }
    }

    test("explicit SerpApi validation uses only SerpApi") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, success("brave"))
        val serpApi = new FakeEngine("serpapi", SearchAccess.Keyed, success("serpapi"))
        val probe = new WebSearchProbe(
            keylessEngines = Nil,
            keyedEngines = List(brave, serpApi),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 1000
        )
        val config = WebSearchConfig(
            selectedEngine = "serpapi",
            braveAPIKey = "brave-secret",
            serpAPIKey = "serpapi-secret"
        )

        probe.probe("Scala programming language", 3, config) match
        {
            case WebSearchProbeResult.Completed(mode, response) =>
                assert(mode == WebSearchProbeMode.Keyed)
                assert(response.servingEngine.contains("serpapi"))
                assert(brave.calls.get() == 0)
                assert(serpApi.calls.get() == 1)
            case WebSearchProbeResult.ConfigurationError(message) => fail(s"Unexpected configuration error: $message")
        }
    }

    test("keyed failure is not masked by keyless fallback during validation") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, failure("brave", SearchFailureKind.Auth))
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, success("alpha"))
        val probe = new WebSearchProbe(
            keylessEngines = List(keyless),
            keyedEngines = List(brave),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 1000
        )

        probe.probe("Scala programming language", 3, WebSearchConfig(braveAPIKey = "secret")) match
        {
            case WebSearchProbeResult.Completed(mode, response) =>
                assert(mode == WebSearchProbeMode.Keyed)
                assert(response.servingEngine.isEmpty)
                assert(response.attempts.size == 1)
                assert(brave.calls.get() == 1)
                assert(keyless.calls.get() == 0)
            case WebSearchProbeResult.ConfigurationError(message) => fail(s"Unexpected configuration error: $message")
        }
    }

    test("auto without keys validates the keyless execution path") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, success("brave"))
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, success("alpha"))
        val probe = new WebSearchProbe(
            keylessEngines = List(keyless),
            keyedEngines = List(brave),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 1000
        )

        probe.probe("Scala programming language", 3, WebSearchConfig()) match
        {
            case WebSearchProbeResult.Completed(mode, response) =>
                assert(mode == WebSearchProbeMode.Keyless)
                assert(response.servingEngine.contains("keyless-scraper"))
                assert(brave.calls.get() == 0)
                assert(keyless.calls.get() == 1)
            case WebSearchProbeResult.ConfigurationError(message) => fail(s"Unexpected configuration error: $message")
        }
    }

    test("explicit provider without a key is a configuration error before network probing") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, success("brave"))
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, success("alpha"))
        val probe = new WebSearchProbe(
            keylessEngines = List(keyless),
            keyedEngines = List(brave),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 1000
        )

        probe.probe("Scala programming language", 3, WebSearchConfig(selectedEngine = "brave")) match
        {
            case WebSearchProbeResult.ConfigurationError(message) =>
                assert(message.contains("no API key"))
                assert(brave.calls.get() == 0)
                assert(keyless.calls.get() == 0)
            case WebSearchProbeResult.Completed(_, _) => fail("Missing explicit key should not be network-validated")
        }
    }

    test("unknown explicit provider is a configuration error") {
        val probe = new WebSearchProbe(keylessEngines = Nil, keyedEngines = Nil)
        probe.probe("Scala programming language", 3, WebSearchConfig(selectedEngine = "serper")) match
        {
            case WebSearchProbeResult.ConfigurationError(message) =>
                assert(message.contains("not recognized"))
                assert(message.contains("serpapi"))
            case WebSearchProbeResult.Completed(_, _)             => fail("Unknown provider should not be network-validated")
        }
    }
}
