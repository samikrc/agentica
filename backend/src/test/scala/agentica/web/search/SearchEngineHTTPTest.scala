package agentica.web.search

import com.sun.net.httpserver.HttpServer
import org.scalatest.funsuite.AnyFunSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/** Local-server HTTP integration tests for search engines; no public network is used. */
class SearchEngineHTTPTest extends AnyFunSuite
{

    private case class ObservedRequest(method: String, path: String, query: String, headers: Map[String, String], body: String)

    /**
     *  Runs a local HTTP server, captures requests, and invokes a search engine against it.
     *  @param status   HTTP status returned for every request.
     *  @param response Response body returned for every request.
     *  @param call     Engine invocation receiving the local endpoint URL.
     *  @return         Captured requests in arrival order.
     */
    private def captureRequests(status: Int, response: String)(call: String => Unit): List[ObservedRequest] =
    {
        val observed = ConcurrentLinkedQueue[ObservedRequest]()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/", exchange =>
        {
            val requestBody = String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
            val headers = exchange.getRequestHeaders.asScala.map { case (name, values) =>
                name.toLowerCase -> values.asScala.mkString(",")
            }.toMap
            observed.add(ObservedRequest(
                method = exchange.getRequestMethod,
                path = exchange.getRequestURI.getPath,
                query = Option(exchange.getRequestURI.getRawQuery).getOrElse(""),
                headers = headers,
                body = requestBody
            ))
            val bytes = response.getBytes(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(status, bytes.length)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        })
        server.start()
        try
        {
            call(s"http://127.0.0.1:${server.getAddress.getPort}")
            observed.asScala.toList
        }
        finally server.stop(0)
    }

    /**
     *  Extracts successful results or fails the test.
     *  @param outcome  Engine outcome.
     *  @return         Successful results.
     */
    private def successfulResults(outcome: SearchEngineOutcome): List[SearchResult] =
        outcome match
        {
            case SearchEngineOutcome.Results(results) => results
            case SearchEngineOutcome.Failed(error)    => fail(s"Expected success, got ${error.kind}: ${error.message}")
        }

    test("Bing RSS engine sends query parameters and parses a local RSS response") {
        val rss = """<?xml version="1.0"?><rss><channel><item><title>Local</title><link>https://example.com/</link><description>Local snippet</description></item></channel></rss>"""
        var outcome: SearchEngineOutcome = null
        val requests = captureRequests(200, rss) { endpoint =>
            outcome = new BingRSSEngine(endpoint).search("scala test", 3, WebSearchConfig())
        }

        assert(requests.size == 1)
        assert(requests.head.query.contains("q=scala+test") || requests.head.query.contains("q=scala%20test"))
        assert(requests.head.query.contains("format=rss"))
        assert(successfulResults(outcome).head.title == "Local")
    }

    test("keyless HTTP refusal is classified without throwing") {
        var outcome: SearchEngineOutcome = null
        captureRequests(403, "forbidden") { endpoint =>
            outcome = new MojeekEngine(endpoint).search("scala", 3, WebSearchConfig())
        }

        outcome match
        {
            case SearchEngineOutcome.Failed(error) => assert(error.kind == SearchFailureKind.Refused)
            case SearchEngineOutcome.Results(_)    => fail("Expected refusal failure")
        }
    }

    test("DuckDuckGo HTTP 202 anomaly page is classified as a challenge") {
        val challenge = """<html><body><form id="challenge-form" action="//duckduckgo.com/anomaly.js?sv=lite"><div class="anomaly-modal__title">Unfortunately, bots use DuckDuckGo too.</div></form></body></html>"""
        var outcome: SearchEngineOutcome = null
        captureRequests(202, challenge) { endpoint =>
            outcome = new DDGLiteEngine(endpoint).search("scala", 3, WebSearchConfig())
        }

        outcome match
        {
            case SearchEngineOutcome.Failed(error) => assert(error.kind == SearchFailureKind.Captcha)
            case SearchEngineOutcome.Results(_)    => fail("Expected challenge failure")
        }
    }

    test("Brave engine sends subscription token and count") {
        val body = """{"web":{"results":[{"title":"Brave","url":"https://example.com/","description":"snippet"}]}}"""
        var outcome: SearchEngineOutcome = null
        val requests = captureRequests(200, body) { endpoint =>
            outcome = new BraveSearchEngine(endpoint).search("scala", 7, WebSearchConfig(braveAPIKey = "brave-secret"))
        }

        assert(requests.size == 1)
        assert(requests.head.headers.get("x-subscription-token").contains("brave-secret"))
        assert(requests.head.query.contains("count=7"))
        assert(successfulResults(outcome).head.engine == "brave")
    }

    test("Brave invalid subscription token is classified as an authentication failure") {
        val body = """{"error":{"code":"SUBSCRIPTION_TOKEN_INVALID","detail":"The provided subscription token is invalid.","status":422}}"""
        var outcome: SearchEngineOutcome = null
        captureRequests(422, body) { endpoint =>
            outcome = new BraveSearchEngine(endpoint).search("scala test", 3, WebSearchConfig(braveAPIKey = "bad-key"))
        }

        outcome match
        {
            case SearchEngineOutcome.Failed(error) =>
                assert(error.kind == SearchFailureKind.Auth)
                assert(error.statusCode.contains(422))
            case SearchEngineOutcome.Results(_) => fail("Expected invalid-token failure")
        }
    }

    test("SerpApi engine sends Google search parameters with the API key in the query") {
        val body = """{"search_metadata":{"status":"Success"},"organic_results":[{"position":1,"title":"SerpApi","link":"https://example.com/","snippet":"snippet"}]}"""
        var outcome: SearchEngineOutcome = null
        val requests = captureRequests(200, body) { endpoint =>
            outcome = new SerpApiSearchEngine(endpoint).search("scala test", 7, WebSearchConfig(serpAPIKey = "serpapi-secret"))
        }

        assert(requests.size == 1)
        assert(requests.head.method == "GET")
        assert(requests.head.query.contains("engine=google_light"))
        assert(requests.head.query.contains("api_key=serpapi-secret"))
        assert(requests.head.query.contains("output=json"))
        assert(requests.head.query.contains("q=scala+test") || requests.head.query.contains("q=scala%20test"))
        assert(!requests.head.query.contains("num="))
        assert(successfulResults(outcome).head.engine == "serpapi")
    }

    test("SerpApi invalid API key response is classified as an authentication failure") {
        var outcome: SearchEngineOutcome = null
        captureRequests(401, """{"error":"Invalid API key"}""") { endpoint =>
            outcome = new SerpApiSearchEngine(endpoint).search("scala test", 3, WebSearchConfig(serpAPIKey = "bad-key"))
        }

        outcome match
        {
            case SearchEngineOutcome.Failed(error) =>
                assert(error.kind == SearchFailureKind.Auth)
                assert(error.statusCode.contains(401))
            case SearchEngineOutcome.Results(_) => fail("Expected invalid-key failure")
        }
    }

    test("Tavily engine posts bearer-authenticated JSON") {
        val body = """{"results":[{"title":"Tavily","url":"https://example.com/","content":"snippet"}]}"""
        var outcome: SearchEngineOutcome = null
        val requests = captureRequests(200, body) { endpoint =>
            outcome = new TavilySearchEngine(endpoint).search("scala", 6, WebSearchConfig(tavilyAPIKey = "tavily-secret"))
        }

        assert(requests.size == 1)
        assert(requests.head.method == "POST")
        assert(requests.head.headers.get("authorization").contains("Bearer tavily-secret"))
        assert(requests.head.headers.get("content-type").contains("application/json"))
        val payload = ujson.read(requests.head.body)
        assert(payload("query").str == "scala")
        assert(payload("max_results").num == 6)
        assert(successfulResults(outcome).head.engine == "tavily")
    }

    test("Tavily domain search sends a native hard domain filter") {
        val body = """{"results":[{"title":"SEC","url":"https://www.sec.gov/","content":"snippet"}]}"""
        var outcome: SearchEngineOutcome = null
        val requests = captureRequests(200, body) { endpoint =>
            outcome = new TavilySearchEngine(endpoint)
                .searchWithDomain("10-K revenue", 6, WebSearchConfig(tavilyAPIKey = "tavily-secret"), "sec.gov")
        }

        assert(requests.size == 1)
        val payload = ujson.read(requests.head.body)
        assert(payload("query").str == "10-K revenue")
        assert(payload("include_domains").arr.map(_.str).toList == List("sec.gov"))
        assert(successfulResults(outcome).head.title == "SEC")
    }

    test("You.com engine posts API-key-authenticated JSON") {
        val body = """{"results":{"web":[{"title":"You","url":"https://example.com/","description":"snippet"}]}}"""
        var outcome: SearchEngineOutcome = null
        val requests = captureRequests(200, body) { endpoint =>
            outcome = new YouSearchEngine(endpoint).search("scala", 4, WebSearchConfig(youAPIKey = "you-secret"))
        }

        assert(requests.size == 1)
        assert(requests.head.method == "POST")
        assert(requests.head.headers.get("x-api-key").contains("you-secret"))
        assert(requests.head.headers.get("content-type").contains("application/json"))
        val payload = ujson.read(requests.head.body)
        assert(payload("query").str == "scala")
        assert(payload("count").num == 4)
        assert(successfulResults(outcome).head.engine == "you")
    }

    test("Wikipedia engine performs exactly one OpenSearch call and one batched extract call") {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val actions = ConcurrentLinkedQueue[String]()
        server.createContext("/", exchange =>
        {
            val query = Option(exchange.getRequestURI.getRawQuery).getOrElse("")
            val action = query.split("&").find(_.startsWith("action=")).map(_.stripPrefix("action=")).getOrElse("")
            actions.add(action)
            val body =
                if (action == "opensearch") {
                    val host = exchange.getRequestHeaders.getFirst("Host")
                    s"""["scala",["Scala (programming language)"],["programming language"],["http://$host/wiki/Scala_(programming_language)"]]"""
                }
                else """{"query":{"pages":[{"title":"Scala (programming language)","extract":"Scala is a programming language."}]}}"""
            val bytes = body.getBytes(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.length)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        })
        server.start()
        try
        {
            val endpoint = s"http://127.0.0.1:${server.getAddress.getPort}"
            val results = successfulResults(new WikipediaEngine(endpoint).search("scala", 3, WebSearchConfig()))
            assert(results.size == 1)
            assert(results.head.snippet == "Scala is a programming language.")
            assert(actions.asScala.toList == List("opensearch", "query"))
        }
        finally server.stop(0)
    }
}
