package agentica.tools.web

import agentica.agent.AgentEvent
import agentica.llm.{LLMProvider, LLMResponse, ToolSpec}
import agentica.permissions.{GrantDecision, PermissionCoordinator, ScopeStore}
import agentica.session.{MemoryStore, Message, Session}
import agentica.shell.{ScratchProvenance, SessionScratchpad}
import agentica.tools.{DataServices, ExecutionContext, ModelProviders, PermissionServices, ToolRuntimeSettings, ToolStatus, UntrustedContent}
import agentica.web.search.{SearchAccess, SearchAttempt, SearchCoordinator, SearchEngineOutcome, SearchFailure, SearchFailureKind, SearchResponse, SearchResult, WebSearchConfig}
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable.ListBuffer

/** Unit tests for the `web_search` tool adapter. */
class WebSearchTest extends AnyFunSuite
{

    private class StubCoordinator(response: SearchResponse) extends SearchCoordinator(keylessEngines = Nil, keyedEngines = Nil)
    {
        var seenConfig: Option[WebSearchConfig] = None
        var seenDomain: Option[String] = None

        override def search(
            query: String,
            maxResults: Int,
            config: WebSearchConfig,
            domain: Option[String],
            onProgress: (SearchAttempt, Int, Int) => Unit
        ): SearchResponse =
        {
            seenConfig = Some(config)
            seenDomain = domain
            response.attempts.zipWithIndex.foreach { case (attempt, index) =>
                onProgress(attempt, index + 1, response.attempts.size)
            }
            response
        }
    }

    private val allGrants: ScopeStore = new ScopeStore {
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean = true
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit = ()
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
        def deleteForSession(sessionId: String): Unit = ()
    }

    private val nullProvider: LLMProvider = new LLMProvider {
        val modelName: String = "null"
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            throw UnsupportedOperationException("not used")
        override def streamResponses(input: List[Message], onToken: String => Unit,
                                     previousResponseId: Option[String],
                                     tools: List[ToolSpec]): LLMResponse =
            throw UnsupportedOperationException("not used")
    }

    /**
     *  Builds a context with a fresh scratchpad and recording event sink.
     *  @param events  Buffer receiving emitted agent events.
     *  @return        Execution context for web-search tool tests.
     */
    private def ctx(events: ListBuffer[AgentEvent]): (ExecutionContext, SessionScratchpad) =
    {
        val scratchpad = SessionScratchpad()
        val context = ExecutionContext(
            session         = Session("s1", "Test", "", "", "test-model", Some("/tmp")),
            traceId         = "web-search-test",
            onEvent         = events += _,
            permissions     = PermissionServices(
                scopeStore  = allGrants,
                coordinator = new PermissionCoordinator("web-search-test")
            ),
            data            = DataServices(
                scratchpad  = scratchpad,
                memoryStore = MemoryStore.Empty
            ),
            models          = ModelProviders(
                llm = nullProvider,
                vlm = None
            ),
            runtimeSettings = ToolRuntimeSettings(
                webSearch = WebSearchConfig(braveAPIKey = "secret-key")
            )
        )
        context -> scratchpad
    }

    /**
     *  Builds a representative successful coordinator response.
     *  @return  Successful response with one result and one attempt.
     */
    private def successfulResponse(): SearchResponse =
    {
        val result = SearchResult("Example", "https://example.com/page", "Useful snippet", "alpha", 1)
        SearchResponse(
            query = "example",
            results = List(result),
            attempts = List(SearchAttempt("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(List(result)), 12)),
            servingEngine = Some("keyless-scraper")
        )
    }

    test("validate requires a non-empty query") {
        val tool = new WebSearch()
        assert(tool.validate(Map.empty).isLeft)
        assert(tool.validate(Map("query" -> "  ")).isLeft)
    }

    test("validate requires at least two distinct search terms") {
        val tool = new WebSearch()
        assert(tool.validate(Map("query" -> "scala")).isLeft)
        assert(tool.validate(Map("query" -> "scala scala")).isLeft)
        assert(tool.validate(Map("query" -> "scala 3")).isRight)
        assert(tool.validate(Map("query" -> "virtual-threads")).isRight)
    }

    test("validate defaults and clamps max_results") {
        val tool = new WebSearch()
        assert(tool.validate(Map("query" -> "scala 3")).toOption.get.maxResults == 5)
        assert(tool.validate(Map("query" -> "scala 3", "max_results" -> "0")).toOption.get.maxResults == 1)
        assert(tool.validate(Map("query" -> "scala 3", "max_results" -> "99")).toOption.get.maxResults == 10)
        assert(tool.validate(Map("query" -> "scala 3", "max_results" -> "abc")).isLeft)
    }

    test("execute uses context configuration and emits per-engine progress") {
        val response = successfulResponse()
        val coordinator = new StubCoordinator(response)
        val tool = new WebSearch(coordinator)
        val events = ListBuffer.empty[AgentEvent]
        val (context, _) = ctx(events)

        val input = tool.validate(Map("query" -> "example query")).toOption.get
        val output = tool.execute(input, context)

        assert(output.response.results.head.title == "Example")
        assert(coordinator.seenConfig.exists(_.braveAPIKey == "secret-key"))
        assert(events.collect { case progress: AgentEvent.ToolProgress => progress }.exists(_.message.contains("alpha returned 1 result")))
    }

    test("render stores structured JSON without secrets and renders numbered markdown results") {
        val response = successfulResponse()
        val tool = new WebSearch(new StubCoordinator(response))
        val events = ListBuffer.empty[AgentEvent]
        val (context, scratchpad) = ctx(events)

        val result = tool.render(WebSearchOutput(response, 5), context)
        assert(result.status == ToolStatus.Ok)
        assert(result.metadata.get("stored").exists(_.startsWith("$scratch/web_search_")))
        assert(result.metadata.get(UntrustedContent.MetadataKey).contains("true"))
        assert(result.body.exists { body =>
            body match
            {
                case agentica.tools.ToolBody.Inline(text) =>
                    text.startsWith(UntrustedContent.Marker) &&
                        text.contains("1. Example") &&
                        text.contains("URL: https://example.com/page") &&
                        text.contains("Snippet: Useful snippet")
                case _ => false
            }
        })

        val storedRef = result.metadata("stored")
        val stored = scratchpad.get(storedRef).get
        assert(stored.sourcePath.matches("web_search_[0-9a-f]{16}\\.json"))
        assert(stored.provenance == ScratchProvenance.UntrustedWeb)
        assert(stored.content.contains("\"servingEngine\""))
        assert(stored.content.contains("\"resultCount\""))
        assert(stored.content.contains("\"untrusted\": true"))
        assert(!stored.content.contains("secret-key"))
    }

    test("render routes oversized markdown bodies to the structured scratchpad reference") {
        val longURL = "https://example.com/" + ("a" * 1600)
        val results = (1 to 10).toList.map { index =>
            SearchResult(s"Result $index", s"$longURL$index", "Useful snippet", "alpha", index)
        }
        val response = SearchResponse(
            query = "example",
            results = results,
            attempts = List(SearchAttempt("alpha", SearchAccess.Keyless, SearchEngineOutcome.Results(results), 12)),
            servingEngine = Some("keyless-scraper")
        )
        val tool = new WebSearch(new StubCoordinator(response))
        val events = ListBuffer.empty[AgentEvent]
        val (context, _) = ctx(events)

        val result = tool.render(WebSearchOutput(response, 10), context)
        assert(result.body.exists(_.isInstanceOf[agentica.tools.ToolBody.ScratchRef]))
        assert(result.metadata.get("stored").exists(_.startsWith("$scratch/web_search_")))
    }

    test("render returns a structured error when every engine fails") {
        val failure = SearchFailure("alpha", SearchFailureKind.Captcha, "captcha")
        val response = SearchResponse(
            query = "example",
            results = Nil,
            attempts = List(SearchAttempt("alpha", SearchAccess.Keyless, SearchEngineOutcome.Failed(failure), 9)),
            servingEngine = None
        )
        val tool = new WebSearch(new StubCoordinator(response))
        val events = ListBuffer.empty[AgentEvent]
        val (context, _) = ctx(events)

        val result = tool.render(WebSearchOutput(response, 5), context)
        result.status match
        {
            case ToolStatus.Err(code, message, hints, _) =>
                assert(code == agentica.tools.ErrorCode.InternalError)
                assert(message.contains("alpha:captcha"))
                assert(hints.exists(_.contains("$scratch/web_search_")))
            case ToolStatus.Ok => fail("Expected error result")
        }
    }

    test("validate normalizes an explicit domain") {
        val tool = new WebSearch()
        val input = tool.validate(Map("query" -> "10-K revenue", "domain" -> "https://www.sec.gov/edgar")).toOption.get
        assert(input.domain.contains("www.sec.gov"))
    }

    test("validate extracts a site restriction from the query") {
        val tool = new WebSearch()
        val input = tool.validate(Map("query" -> "10-K revenue site:sec.gov")).toOption.get
        assert(input.domain.contains("sec.gov"))
    }

    test("validate rejects invalid or conflicting domain restrictions") {
        val tool = new WebSearch()
        assert(tool.validate(Map("query" -> "10-K revenue", "domain" -> "not a domain")).isLeft)
        assert(tool.validate(Map("query" -> "10-K revenue site:not_a_domain")).isLeft)
        assert(tool.validate(Map("query" -> "10-K revenue site:sec.gov", "domain" -> "example.com")).isLeft)
    }

    test("schema exposes query, max_results, and domain for native tool generation") {
        val tool = new WebSearch()
        assert(tool.schema.fullName == "web_search")
        assert(tool.schema.args.exists(arg => arg.name == "query" && arg.required))
        assert(tool.schema.args.exists(arg => arg.name == "max_results" && !arg.required))
        assert(tool.schema.args.exists(arg => arg.name == "domain" && !arg.required))
    }

    test("registry exposes web_search as a native schema and converts JSON arguments") {
        val registry = agentica.shell.CommandRegistry()
        registry.register(new WebSearch(new StubCoordinator(successfulResponse())))

        assert(registry.nativeToolSchemas.exists(_.name == "web_search"))
        assert(registry.commandFromNative("web_search", """{"query":"scala 3","max_results":7}""") ==
            Right(agentica.shell.Command("web", "search", Map("query" -> "scala 3", "max_results" -> "7"))))
    }
}
