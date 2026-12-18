package agentica.web.search

import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicInteger

/** Unit tests for keyed routing, keyless fan-out, fallback, and circuit breaking. */
class SearchCoordinatorTest extends AnyFunSuite
{

    private class FakeEngine(
        override val name: String,
        override val access: SearchAccess,
        outcome: SearchEngineOutcome,
        delayMs: Long = 0L,
        keylessAvailable: Boolean = true,
        override val supportsDomain: Boolean = true
    ) extends SearchEngine
    {
        val calls = new AtomicInteger(0)
        var lastQuery: Option[String] = None

        override def isAvailable(config: WebSearchConfig): Boolean =
            if (access == SearchAccess.Keyed) config.keyFor(name).nonEmpty else keylessAvailable

        override def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome =
        {
            calls.incrementAndGet()
            lastQuery = Some(query)
            if (delayMs > 0) Thread.sleep(delayMs)
            outcome
        }
    }

    /**
     *  Builds a compact result fixture.
     *  @param title     Result title.
     *  @param url       Result URL.
     *  @param engine    Supplying engine.
     *  @param position  One-based rank.
     *  @return          Search result fixture.
     */
    private def hit(title: String, url: String, engine: String, position: Int = 1): SearchResult =
        SearchResult(title, url, s"snippet for $title", engine, position)

    /**
     *  Builds a classified failure outcome fixture.
     *  @param kind  Failure classification.
     *  @return      Failed engine outcome.
     */
    private def failure(kind: SearchFailureKind = SearchFailureKind.Server): SearchEngineOutcome =
        SearchEngineOutcome.Failed(SearchFailure("failed-engine", kind, "simulated failure"))

    test("production keyed engines include SerpApi at the end of automatic priority") {
        assert(SearchCoordinator.defaultKeyedEngines.map(_.name) == List("brave", "tavily", "you", "serpapi"))
    }

    test("no configured key uses keyless fan-out and fuses results") {
        val first = new FakeEngine("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Shared", "https://www.example.com/page/?utm_source=x", "alpha", 1)
        )))
        val second = new FakeEngine("beta", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Shared", "https://example.com/page", "beta", 1),
            hit("Other", "https://other.example/", "beta", 2)
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = List(first, second),
            keyedEngines = Nil,
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )

        val response = coordinator.search("query", 10, WebSearchConfig())
        assert(response.servingEngine.contains("keyless-scraper"))
        assert(response.results.size == 2)
        assert(response.results.head.url == "https://example.com/page")
        assert(first.calls.get() == 1)
        assert(second.calls.get() == 1)
    }

    test("configured keyed engine is used before keyless fan-out") {
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Keyless", "https://keyless.example/", "alpha")
        )))
        val keyed = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Keyed", "https://keyed.example/", "brave")
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = List(keyless),
            keyedEngines = List(keyed),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )

        val response = coordinator.search("query", 5, WebSearchConfig(braveAPIKey = "secret"))
        assert(response.servingEngine.contains("brave"))
        assert(response.results.head.title == "Keyed")
        assert(keyed.calls.get() == 1)
        assert(keyless.calls.get() == 0)
    }

    test("keyed results are canonicalized and deduplicated before serving") {
        val keyed = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("First", "https://www.example.com/page/?utm_source=x", "brave", 1),
            hit("Duplicate", "https://example.com/page", "brave", 2),
            hit("Unsafe", "javascript:alert(1)", "brave", 3)
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = Nil,
            keyedEngines = List(keyed),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )

        val response = coordinator.search("query", 5, WebSearchConfig(braveAPIKey = "secret"))
        assert(response.results.size == 1)
        assert(response.results.head.url == "https://example.com/page")
        assert(response.results.head.title == "First")
    }

    test("keyed failure falls back to keyless fan-out with a fallback reason") {
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Keyless", "https://keyless.example/", "alpha")
        )))
        val keyed = new FakeEngine("brave", SearchAccess.Keyed, failure(SearchFailureKind.RateLimited))
        val coordinator = new SearchCoordinator(
            keylessEngines = List(keyless),
            keyedEngines = List(keyed),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )

        val response = coordinator.search("query", 5, WebSearchConfig(braveAPIKey = "secret"))
        assert(response.servingEngine.contains("keyless-scraper"))
        assert(response.fallbackReason.exists(_.contains("brave")))
        assert(response.results.head.title == "Keyless")
        assert(response.attempts.size == 2)
    }

    test("automatic keyed cascade tries the next configured provider after failure") {
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Keyless", "https://keyless.example/", "alpha")
        )))
        val brave = new FakeEngine("brave", SearchAccess.Keyed, failure(SearchFailureKind.RateLimited))
        val tavily = new FakeEngine("tavily", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Tavily", "https://tavily.example/", "tavily")
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = List(keyless),
            keyedEngines = List(brave, tavily),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )
        val config = WebSearchConfig(braveAPIKey = "brave-key", tavilyAPIKey = "tavily-key")

        val response = coordinator.search("query", 5, config)
        assert(response.servingEngine.contains("tavily"))
        assert(response.results.head.title == "Tavily")
        assert(brave.calls.get() == 1)
        assert(tavily.calls.get() == 1)
        assert(keyless.calls.get() == 0)
    }

    test("explicit keyed provider failure falls through to the automatic cascade") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Brave", "https://brave.example/", "brave")
        )))
        val serpApi = new FakeEngine("serpapi", SearchAccess.Keyed, failure(SearchFailureKind.RateLimited))
        val coordinator = new SearchCoordinator(
            keylessEngines = Nil,
            keyedEngines = List(brave, serpApi),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )
        val config = WebSearchConfig(
            selectedEngine = "serpapi",
            braveAPIKey = "brave-key",
            serpAPIKey = "serpapi-key"
        )

        val response = coordinator.search("query", 5, config)
        assert(response.servingEngine.contains("brave"))
        assert(response.results.head.title == "Brave")
        assert(serpApi.calls.get() == 1)
        assert(brave.calls.get() == 1)
    }

    test("empty keyed success stops the cascade and does not escalate") {
        val empty = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(Nil))
        val next = new FakeEngine("tavily", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Tavily", "https://tavily.example/", "tavily")
        )))
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Keyless", "https://keyless.example/", "alpha")
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = List(keyless),
            keyedEngines = List(empty, next),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )
        val config = WebSearchConfig(braveAPIKey = "brave-key", tavilyAPIKey = "tavily-key")

        val response = coordinator.search("query", 5, config)
        assert(response.servingEngine.contains("brave"))
        assert(response.results.isEmpty)
        assert(empty.calls.get() == 1)
        assert(next.calls.get() == 0)
        assert(keyless.calls.get() == 0)
    }

    test("all configured keyed providers failing falls back to keyless fan-out") {
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Keyless", "https://keyless.example/", "alpha")
        )))
        val brave = new FakeEngine("brave", SearchAccess.Keyed, failure(SearchFailureKind.RateLimited))
        val tavily = new FakeEngine("tavily", SearchAccess.Keyed, failure(SearchFailureKind.Timeout))
        val coordinator = new SearchCoordinator(
            keylessEngines = List(keyless),
            keyedEngines = List(brave, tavily),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )
        val config = WebSearchConfig(braveAPIKey = "brave-key", tavilyAPIKey = "tavily-key")

        val response = coordinator.search("query", 5, config)
        assert(response.servingEngine.contains("keyless-scraper"))
        assert(response.fallbackReason.exists(_.contains("brave")))
        assert(response.fallbackReason.exists(_.contains("tavily")))
        assert(response.results.head.title == "Keyless")
        assert(brave.calls.get() == 1)
        assert(tavily.calls.get() == 1)
        assert(keyless.calls.get() == 1)
    }

    test("explicit provider selection overrides automatic priority") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Brave", "https://brave.example/", "brave")
        )))
        val tavily = new FakeEngine("tavily", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Tavily", "https://tavily.example/", "tavily")
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = Nil,
            keyedEngines = List(brave, tavily),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )
        val config = WebSearchConfig(selectedEngine = "tavily", braveAPIKey = "brave-key", tavilyAPIKey = "tavily-key")

        val response = coordinator.search("query", 5, config)
        assert(response.servingEngine.contains("tavily"))
        assert(brave.calls.get() == 0)
        assert(tavily.calls.get() == 1)
    }

    test("automatic priority can select SerpApi when it is the only configured keyed engine") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Brave", "https://brave.example/", "brave")
        )))
        val serpApi = new FakeEngine("serpapi", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("SerpApi", "https://serpapi.example/", "serpapi")
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = Nil,
            keyedEngines = List(brave, serpApi),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )

        val response = coordinator.search("query", 5, WebSearchConfig(serpAPIKey = "serpapi-key"))
        assert(response.servingEngine.contains("serpapi"))
        assert(brave.calls.get() == 0)
        assert(serpApi.calls.get() == 1)
    }

    test("explicit SerpApi selection overrides automatic priority") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Brave", "https://brave.example/", "brave")
        )))
        val serpApi = new FakeEngine("serpapi", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("SerpApi", "https://serpapi.example/", "serpapi")
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = Nil,
            keyedEngines = List(brave, serpApi),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )
        val config = WebSearchConfig(
            selectedEngine = "serpapi",
            braveAPIKey = "brave-key",
            serpAPIKey = "serpapi-key"
        )

        val response = coordinator.search("query", 5, config)
        assert(response.servingEngine.contains("serpapi"))
        assert(brave.calls.get() == 0)
        assert(serpApi.calls.get() == 1)
    }

    test("explicit provider without a key falls back to keyless fan-out") {
        val keyless = new FakeEngine("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Keyless", "https://keyless.example/", "alpha")
        )))
        val brave = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(Nil))
        val coordinator = new SearchCoordinator(
            keylessEngines = List(keyless),
            keyedEngines = List(brave),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )
        val config = WebSearchConfig(selectedEngine = "brave")

        val response = coordinator.search("query", 5, config)
        assert(response.servingEngine.contains("keyless-scraper"))
        assert(response.fallbackReason.exists(_.contains("no API key")))
        assert(brave.calls.get() == 0)
    }

    test("domain restriction filters off-domain results and appends site to the query") {
        val keyed = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Filing", "https://www.sec.gov/Archives/filing", "brave", 1),
            hit("Off domain", "https://example.com/article", "brave", 2)
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = Nil,
            keyedEngines = List(keyed),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )

        val response = coordinator.search("revenue growth", 5, WebSearchConfig(braveAPIKey = "secret"), Some("sec.gov"))
        assert(response.servingEngine.contains("brave"))
        assert(response.results.map(_.title) == List("Filing"))
        assert(keyed.lastQuery.exists(_.contains("site:sec.gov")))
    }

    test("keyed provider returning only off-domain results fails over to the next provider") {
        val brave = new FakeEngine("brave", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Off domain", "https://example.com/article", "brave", 1)
        )))
        val tavily = new FakeEngine("tavily", SearchAccess.Keyed, SearchEngineOutcome.Results(List(
            hit("Filing", "https://www.sec.gov/Archives/filing", "tavily", 1)
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = Nil,
            keyedEngines = List(brave, tavily),
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )
        val config = WebSearchConfig(braveAPIKey = "brave-key", tavilyAPIKey = "tavily-key")

        val response = coordinator.search("revenue growth", 5, config, Some("sec.gov"))
        assert(response.servingEngine.contains("tavily"))
        assert(response.results.map(_.title) == List("Filing"))
        assert(brave.calls.get() == 1)
        assert(tavily.calls.get() == 1)
    }

    test("domain restriction skips keyless engines that cannot honor it") {
        val keyless = new FakeEngine(
            "wikipedia",
            SearchAccess.Keyless,
            SearchEngineOutcome.Results(List(
                hit("Wikipedia", "https://en.wikipedia.org/wiki/Example", "wikipedia", 1)
            )),
            supportsDomain = false
        )
        val coordinator = new SearchCoordinator(
            keylessEngines = List(keyless),
            keyedEngines = Nil,
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )

        val response = coordinator.search("revenue growth", 5, WebSearchConfig(), Some("sec.gov"))
        assert(response.results.isEmpty)
        assert(keyless.calls.get() == 0)
    }

    test("successful empty keyless response is still a successful search") {
        val empty = new FakeEngine("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(Nil))
        val coordinator = new SearchCoordinator(
            keylessEngines = List(empty),
            keyedEngines = Nil,
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )

        val response = coordinator.search("obscure query", 5, WebSearchConfig())
        assert(response.servingEngine.contains("keyless-scraper"))
        assert(response.results.isEmpty)
    }

    test("repeated failures open the circuit and later calls skip the engine") {
        val failing = new FakeEngine("alpha", SearchAccess.Keyless, failure())
        val health = new SearchHealth(maxConsecutiveFailures = 2, cooldownMs = 60000)
        val coordinator = new SearchCoordinator(
            keylessEngines = List(failing),
            keyedEngines = Nil,
            health = health,
            perEngineTimeoutMs = 1000,
            overallTimeoutMs = 2000
        )

        coordinator.search("one", 5, WebSearchConfig())
        coordinator.search("two", 5, WebSearchConfig())
        val third = coordinator.search("three", 5, WebSearchConfig())

        assert(failing.calls.get() == 2)
        assert(third.attempts.exists { attempt =>
            attempt.outcome match
            {
                case SearchEngineOutcome.Failed(error) => error.kind == SearchFailureKind.CircuitOpen
                case SearchEngineOutcome.Results(_)      => false
            }
        })
    }

    test("engine overrun is classified as a timeout without failing the whole coordinator") {
        val slow = new FakeEngine("slow", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Slow", "https://slow.example/", "slow")
        )), delayMs = 500)
        val fast = new FakeEngine("fast", SearchAccess.Keyless, SearchEngineOutcome.Results(List(
            hit("Fast", "https://fast.example/", "fast")
        )))
        val coordinator = new SearchCoordinator(
            keylessEngines = List(slow, fast),
            keyedEngines = Nil,
            perEngineTimeoutMs = 100,
            overallTimeoutMs = 500
        )

        val response = coordinator.search("query", 5, WebSearchConfig())
        assert(response.servingEngine.contains("keyless-scraper"))
        assert(response.results.head.title == "Fast")
        assert(response.attempts.exists { attempt =>
            attempt.outcome match
            {
                case SearchEngineOutcome.Failed(error) => error.kind == SearchFailureKind.Timeout
                case SearchEngineOutcome.Results(_)      => false
            }
        })
    }
}
