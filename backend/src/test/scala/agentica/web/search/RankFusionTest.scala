package agentica.web.search

import org.scalatest.funsuite.AnyFunSuite

/** Unit tests for reciprocal-rank fusion. */
class RankFusionTest extends AnyFunSuite
{

    /**
     *  Builds a compact search result fixture.
     *  @param url       Result URL.
     *  @param engine    Supplying engine.
     *  @param position  One-based rank.
     *  @param snippet   Result snippet.
     *  @return          Search result fixture.
     */
    private def result(url: String, engine: String, position: Int, snippet: String = "snippet"): SearchResult =
        SearchResult(s"title-$engine-$position", url, snippet, engine, position)

    test("fuse combines duplicate canonical URLs and uses the best-ranked representative") {
        val fused = RankFusion.fuse(List(
            List(
                result("https://other.example/page", "a", 1),
                result("https://www.example.com/page/?utm_source=x#top", "a", 2, "short")
            ),
            List(result("https://example.com/page", "b", 1, "a much richer snippet"))
        ), maxResults = 10)

        assert(fused.head.url == "https://example.com/page")
        assert(fused.head.engine == "b")
        assert(fused.head.snippet == "a much richer snippet")
        assert(fused.size == 2)
    }

    test("fuse renumbers final positions one-based in fused order") {
        val fused = RankFusion.fuse(List(List(
            result("https://a.example/", "a", 1),
            result("https://b.example/", "a", 2)
        )), maxResults = 2)
        assert(fused.map(_.position) == List(1, 2))
    }

    test("fuse drops invalid URLs and respects maxResults") {
        val fused = RankFusion.fuse(List(List(
            result("javascript:alert(1)", "a", 1),
            result("https://a.example/", "a", 2),
            result("https://b.example/", "a", 3)
        )), maxResults = 1)
        assert(fused.map(_.url) == List("https://a.example/"))
    }

    test("fuse returns no results for non-positive maxResults") {
        assert(RankFusion.fuse(List(List(result("https://a.example/", "a", 1))), 0).isEmpty)
    }
}
