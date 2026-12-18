package agentica.web.search

import org.scalatest.funsuite.AnyFunSuite

/** Unit tests for domain normalization, extraction, and result matching. */
class SearchDomainTest extends AnyFunSuite
{

    test("normalizes hostnames and URLs") {
        assert(SearchDomain.normalize("sec.gov").contains("sec.gov"))
        assert(SearchDomain.normalize("https://www.sec.gov/edgar").contains("www.sec.gov"))
        assert(SearchDomain.normalize("Docs.Example.COM.").contains("docs.example.com"))
        assert(SearchDomain.normalize("example.com:8443").contains("example.com"))
    }

    test("rejects malformed domains and wildcards") {
        assert(SearchDomain.normalize("").isEmpty)
        assert(SearchDomain.normalize("not a domain").isEmpty)
        assert(SearchDomain.normalize("*.example.com").isEmpty)
        assert(SearchDomain.normalize("https://").isEmpty)
    }

    test("extracts a site restriction from a query") {
        assert(SearchDomain.siteInQuery("10-K revenue site:sec.gov").contains("sec.gov"))
        assert(SearchDomain.siteInQuery("site:docs.example.com scala").contains("docs.example.com"))
        assert(SearchDomain.siteInQuery("no restriction").isEmpty)
    }

    test("matches the requested domain and its subdomains") {
        assert(SearchDomain.matches("https://sec.gov/filing", "sec.gov"))
        assert(SearchDomain.matches("https://www.sec.gov/filing", "sec.gov"))
        assert(!SearchDomain.matches("https://example.com/sec.gov", "sec.gov"))
        assert(!SearchDomain.matches("javascript:alert(1)", "sec.gov"))
    }

    test("adds a site restriction only when absent") {
        assert(SearchDomain.restrictQuery("revenue growth", "sec.gov") == "revenue growth site:sec.gov")
        assert(SearchDomain.restrictQuery("revenue site:sec.gov", "sec.gov") == "revenue site:sec.gov")
    }
}
