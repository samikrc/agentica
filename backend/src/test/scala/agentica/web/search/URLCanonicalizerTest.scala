package agentica.web.search

import org.scalatest.funsuite.AnyFunSuite

/** Unit tests for [[URLCanonicalizer]]. */
class URLCanonicalizerTest extends AnyFunSuite
{

    test("canonicalize lowercases scheme and host, strips www, default port, fragment, tracking parameters, and trailing slash") {
        val canonical = URLCanonicalizer.canonicalize(
            "HTTP://WWW.Example.COM:80/a/./b/?b=2&utm_source=x&a=1#fragment"
        )
        assert(canonical.contains("http://example.com/a/b?a=1&b=2"))
    }

    test("canonicalize sorts query parameters for stable deduplication") {
        val first  = URLCanonicalizer.canonicalize("https://example.com/page?z=1&a=2")
        val second = URLCanonicalizer.canonicalize("https://www.example.com/page/?a=2&z=1")
        assert(first == second)
    }

    test("canonicalize retains non-default ports and meaningful query parameters") {
        val canonical = URLCanonicalizer.canonicalize("https://example.com:8443/search?q=scala%20rocks")
        assert(canonical.contains("https://example.com:8443/search?q=scala%20rocks"))
    }

    test("canonicalize percent-encodes exactly once and preserves encoded reserved characters") {
        assert(URLCanonicalizer.canonicalize("https://example.com/search?q=a%26b%3Dc")
            .contains("https://example.com/search?q=a%26b%3Dc"))
    }

    test("canonicalize preserves path escapes without double-encoding them") {
        assert(URLCanonicalizer.canonicalize("https://example.com/a%20b/%7euser/x%2fy")
            .contains("https://example.com/a%20b/~user/x%2Fy"))
    }

    test("canonicalize percent-encodes non-ASCII path characters") {
        assert(URLCanonicalizer.canonicalize("https://example.com/café")
            .contains("https://example.com/caf%C3%A9"))
    }

    test("canonicalize accepts protocol-relative URLs as https") {
        assert(URLCanonicalizer.canonicalize("//www.example.com/page").contains("https://example.com/page"))
    }

    test("canonicalize rejects unsafe and non-web schemes") {
        assert(URLCanonicalizer.canonicalize("javascript:alert(1)").isEmpty)
        assert(URLCanonicalizer.canonicalize("data:text/html,hello").isEmpty)
        assert(URLCanonicalizer.canonicalize("file:///etc/passwd").isEmpty)
    }

    test("canonicalize rejects malformed, hostless, and credentialed URLs") {
        assert(URLCanonicalizer.canonicalize("not a url").isEmpty)
        assert(URLCanonicalizer.canonicalize("https:///path").isEmpty)
        assert(URLCanonicalizer.canonicalize("https://user:pass@example.com/").isEmpty)
    }
}
