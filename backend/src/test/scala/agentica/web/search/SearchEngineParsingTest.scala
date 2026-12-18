package agentica.web.search

import org.scalatest.funsuite.AnyFunSuite

import scala.io.{Codec, Source}

/** Parser fixture tests for keyless and keyed search engines. */
class SearchEngineParsingTest extends AnyFunSuite
{

    /**
     *  Loads a compact parser-contract HTML fixture from test resources.
     *  @param name  File name under `websearch/` in test resources.
     *  @return      Fixture contents as UTF-8 text.
     */
    private def fixture(name: String): String =
    {
        val stream = Option(getClass.getResourceAsStream(s"/websearch/$name"))
            .getOrElse(throw new IllegalArgumentException(s"Missing search fixture: $name"))
        val source = Source.fromInputStream(stream)(using Codec.UTF8)
        try source.mkString
        finally source.close()
    }

    /**
     *  Asserts that a parser outcome is a failure of the expected kind.
     *  @param outcome       Outcome returned by a parser.
     *  @param expectedKind  Expected coarse failure classification.
     */
    private def assertFailureKind(outcome: SearchEngineOutcome, expectedKind: SearchFailureKind): Unit =
        outcome match
        {
            case SearchEngineOutcome.Failed(error) => assert(error.kind == expectedKind, s"Expected $expectedKind, got ${error.kind}: ${error.message}")
            case SearchEngineOutcome.Results(_)    => fail(s"Expected $expectedKind failure")
        }

    /**
     *  Extracts successful parser results or fails the test with the parse error.
     *  @param outcome  Outcome returned by a parser.
     *  @return         Successful search results.
     */
    private def successfulResults(outcome: SearchEngineOutcome): List[SearchResult] =
        outcome match
        {
            case SearchEngineOutcome.Results(results) => results
            case SearchEngineOutcome.Failed(error)    => fail(s"Expected successful parse, got ${error.kind}: ${error.message}")
        }

    test("Bing RSS parser extracts title, link, and description") {
        val body =
            """<?xml version="1.0"?>
              |<rss version="2.0"><channel>
              |<item><title>Scala</title><link>https://www.scala-lang.org/</link><description>Scala language documentation</description></item>
              |<item><title>Example</title><link>https://example.com/page</link><description>Example snippet</description></item>
              |</channel></rss>""".stripMargin
        val results = successfulResults(new BingRSSEngine().parse(body, 5))
        assert(results.size == 2)
        assert(results.head.title == "Scala")
        assert(results.head.url == "https://www.scala-lang.org/")
        assert(results.head.snippet == "Scala language documentation")
        assert(results.head.position == 1)
    }

    test("Bing RSS parser classifies challenge markup") {
        new BingRSSEngine().parse("<html><body>captcha challenge-platform</body></html>", 5) match
        {
            case SearchEngineOutcome.Failed(error) => assert(error.kind == SearchFailureKind.Captcha)
            case SearchEngineOutcome.Results(_)    => fail("Expected captcha failure")
        }
    }

    test("DuckDuckGo Lite parser pairs rows and unwraps redirect URLs") {
        val results = successfulResults(new DDGLiteEngine().parse(fixture("ddg-lite-results.html"), 5))
        assert(results.size == 2)
        assert(results.head.title == "Example Title")
        assert(results.head.url == "https://example.com/page?a=1")
        assert(results.head.snippet == "Example snippet text")
        assert(results(1).url == "https://second.example/page")
    }

    test("DuckDuckGo Lite parser treats a recognized no-results page as an empty success") {
        val results = successfulResults(new DDGLiteEngine().parse(fixture("ddg-lite-no-results.html"), 5))
        assert(results.isEmpty)
    }

    test("DuckDuckGo Lite parser classifies challenge pages without captcha wording") {
        assertFailureKind(
            new DDGLiteEngine().parse(fixture("ddg-lite-challenge.html"), 5),
            SearchFailureKind.Captcha
        )
    }

    test("DuckDuckGo Lite parser rejects changed result-shaped markup as malformed") {
        assertFailureKind(
            new DDGLiteEngine().parse(fixture("ddg-lite-changed-shape.html"), 5),
            SearchFailureKind.Malformed
        )
    }

    test("Mojeek parser extracts legacy results and snippets") {
        val results = successfulResults(new MojeekEngine().parse(fixture("mojeek-results-legacy.html"), 5))
        assert(results.size == 2)
        assert(results.head.title == "Example")
        assert(results.head.snippet == "Mojeek snippet")
    }

    test("Mojeek parser extracts current results-standard markup") {
        val results = successfulResults(new MojeekEngine().parse(fixture("mojeek-results-standard.html"), 5))
        assert(results.size == 2)
        assert(results.head.title == "Example")
        assert(results.head.url == "https://example.com/page")
        assert(results.head.snippet == "Mojeek standard snippet")
        assert(results(1).url == "https://second.example/")
    }

    test("Mojeek parser treats a recognized no-results page as an empty success") {
        val results = successfulResults(new MojeekEngine().parse(fixture("mojeek-no-results.html"), 5))
        assert(results.isEmpty)
    }

    test("Mojeek parser classifies captcha pages") {
        assertFailureKind(
            new MojeekEngine().parse(fixture("mojeek-challenge.html"), 5),
            SearchFailureKind.Captcha
        )
    }

    test("Mojeek parser rejects changed result-shaped markup as malformed") {
        assertFailureKind(
            new MojeekEngine().parse(fixture("mojeek-changed-shape.html"), 5),
            SearchFailureKind.Malformed
        )
    }

    test("keyless HTML parsers reject empty successful bodies as malformed") {
        assertFailureKind(new DDGLiteEngine().parse("", 5), SearchFailureKind.Malformed)
        assertFailureKind(new MojeekEngine().parse("", 5), SearchFailureKind.Malformed)
    }

    test("Wikipedia OpenSearch parser extracts bounded candidates") {
        val body = """["scala",["Scala (programming language)","Scala"],["programming language","town"],["https://en.wikipedia.org/wiki/Scala_(programming_language)","https://en.wikipedia.org/wiki/Scala"]]"""
        val candidates = new WikipediaEngine().parseOpenSearch(body, 1)
        assert(candidates.isRight)
        assert(candidates.toOption.get.size == 1)
        assert(candidates.toOption.get.head.title == "Scala (programming language)")
    }

    test("Wikipedia extract parser omits empty and disambiguation pages") {
        val candidates = List(
            WikiCandidate("Good", "https://en.wikipedia.org/wiki/Good", "", 1),
            WikiCandidate("Empty", "https://en.wikipedia.org/wiki/Empty", "", 2),
            WikiCandidate("Disambiguation", "https://en.wikipedia.org/wiki/Disambiguation", "", 3)
        )
        val body =
            """{"query":{"pages":[
              |{"title":"Good","extract":"A useful extract."},
              |{"title":"Empty","extract":""},
              |{"title":"Disambiguation","extract":"Topics may refer to:","pageprops":{"disambiguation":""}}
              |]}}""".stripMargin
        val parsed = new WikipediaEngine().parseExtracts(candidates, body, 5)
        assert(parsed.isRight)
        assert(parsed.toOption.get.map(_.title) == List("Good"))
    }

    test("Brave parser reads web results") {
        val body = """{"web":{"results":[{"title":"Brave","url":"https://example.com/","description":"Brave <strong>snippet</strong> &amp; docs"}]}}"""
        val results = successfulResults(new BraveSearchEngine().parse(body, 5))
        assert(results.size == 1)
        assert(results.head.engine == "brave")
        assert(results.head.snippet == "Brave snippet & docs")
    }

    test("Tavily parser reads result content") {
        val body = """{"results":[{"title":"Tavily","url":"https://example.com/","content":"Tavily content"}]}"""
        val results = successfulResults(new TavilySearchEngine().parse(body, 5))
        assert(results.size == 1)
        assert(results.head.engine == "tavily")
        assert(results.head.snippet == "Tavily content")
    }

    test("You.com parser prefers description and falls back to snippets") {
        val body = """{"results":{"web":[
                     |{"title":"One","url":"https://one.example/","description":"Description","snippets":["ignored"]},
                     |{"title":"Two","url":"https://two.example/","snippets":["first","second"]}
                     |]}}""".stripMargin
        val results = successfulResults(new YouSearchEngine().parse(body, 5))
        assert(results.size == 2)
        assert(results.head.snippet == "Description")
        assert(results(1).snippet == "first second")
    }

    test("SerpApi parser reads organic result title, direct link, and snippet") {
        val body = """{
                     |"search_metadata":{"status":"Success"},
                     |"organic_results":[
                     |{"position":1,"title":"SerpApi","link":"https://example.com/","snippet":"Organic <b>snippet</b> &amp; docs"},
                     |{"position":2,"title":"Skipped","link":"notaurl","snippet":"invalid URL"}
                     |]
                     |}""".stripMargin
        val results = successfulResults(new SerpApiSearchEngine().parse(body, 5))
        assert(results.size == 1)
        assert(results.head.engine == "serpapi")
        assert(results.head.title == "SerpApi")
        assert(results.head.url == "https://example.com/")
        assert(results.head.snippet == "Organic snippet & docs")
    }

    test("SerpApi treats the documented fully-empty success response as a legitimate empty result set") {
        val body = """{
                     |"search_metadata":{"status":"Success"},
                     |"search_information":{"total_results":0,"organic_results_state":"Fully empty"},
                     |"error":"Google hasn't returned any results for this query."
                     |}""".stripMargin
        assert(successfulResults(new SerpApiSearchEngine().parse(body, 5)).isEmpty)
    }

    test("SerpApi classifies non-empty-response API errors as server failures") {
        val body = """{"search_metadata":{"status":"Error"},"error":"Your account does not have permission to use this engine"}"""
        assertFailureKind(new SerpApiSearchEngine().parse(body, 5), SearchFailureKind.Server)
    }

    test("SerpApi redacts API-key material echoed into error diagnostics") {
        val body = """{"search_metadata":{"status":"Error"},"error":"bad request for https://serpapi.com/search?api_key=serpapi-secret&q=scala using serpapi-secret"}"""
        new SerpApiSearchEngine().parse(body, 5, Some("serpapi-secret")) match
        {
            case SearchEngineOutcome.Failed(error) =>
                assert(error.kind == SearchFailureKind.Server)
                assert(!error.message.contains("serpapi-secret"))
                assert(error.message.contains("api_key=[redacted]"))
            case SearchEngineOutcome.Results(_) => fail("Expected SerpApi error failure")
        }
    }

    test("keyed parsers treat absent result collections on successful responses as empty results") {
        assert(successfulResults(new BraveSearchEngine().parse("""{"type":"search","web":null}""", 5)).isEmpty)
        assert(successfulResults(new TavilySearchEngine().parse("""{"query":"q"}""", 5)).isEmpty)
        assert(successfulResults(new YouSearchEngine().parse("""{"results":null}""", 5)).isEmpty)
        assert(successfulResults(new SerpApiSearchEngine().parse("""{"search_metadata":{"status":"Success"}}""", 5)).isEmpty)
    }

    test("keyed parsers tolerate nullable optional snippets and skip nullable required fields") {
        val brave = successfulResults(new BraveSearchEngine().parse(
            """{"web":{"results":[{"title":"Valid","url":"https://example.com","description":null},{"title":null,"url":"https://invalid.example"}]}}""", 5))
        assert(brave.map(_.url) == List("https://example.com"))
        assert(brave.head.snippet.isEmpty)

        val serpApi = successfulResults(new SerpApiSearchEngine().parse(
            """{"organic_results":[{"title":"Valid","link":"https://example.com","snippet":null},{"title":null,"link":"https://invalid.example"}]}""", 5))
        assert(serpApi.map(_.url) == List("https://example.com"))
        assert(serpApi.head.snippet.isEmpty)
    }

    test("keyed parsers classify malformed JSON") {
        new BraveSearchEngine().parse("not json", 5) match
        {
            case SearchEngineOutcome.Failed(error) => assert(error.kind == SearchFailureKind.Malformed)
            case SearchEngineOutcome.Results(_)    => fail("Expected malformed failure")
        }
    }
}
