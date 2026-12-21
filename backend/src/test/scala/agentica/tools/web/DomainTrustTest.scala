package agentica.tools.web

import org.scalatest.funsuite.AnyFunSuite

/** Tests for domain normalization and user-message extraction. */
class DomainTrustTest extends AnyFunSuite
{
    test("canonicalHost lowercases, strips a trailing dot, and folds www") {
        assert(DomainTrust.canonicalHost("WWW.Example.COM.") == "example.com")
        assert(DomainTrust.canonicalHost("docs.python.org") == "docs.python.org")
    }

    test("normalizeEntry accepts URLs, host:port, and bare domains") {
        assert(DomainTrust.normalizeEntry("https://www.example.com/path?q=1").contains("example.com"))
        assert(DomainTrust.normalizeEntry("example.com:8443").contains("example.com"))
        assert(DomainTrust.normalizeEntry("docs.python.org").contains("docs.python.org"))
        assert(DomainTrust.normalizeEntry("not a domain").isEmpty)
    }

    test("configured domains match exact hosts and subdomains only") {
        val entries = Set("example.com")
        assert(DomainTrust.matchesConfigured("example.com", entries))
        assert(DomainTrust.matchesConfigured("docs.example.com", entries))
        assert(!DomainTrust.matchesConfigured("evil-example.com", entries))
        assert(!DomainTrust.matchesConfigured("example.com.evil", entries))
    }

    test("domainsInText finds explicit URLs and bare hosts but ignores file names") {
        val domains = DomainTrust.domainsInText(
            "Read https://www.sec.gov/report and arxiv.org/abs/123, not report.pdf or README.md"
        )
        assert(domains.contains("sec.gov"))
        assert(domains.contains("arxiv.org"))
        assert(!domains.contains("report.pdf"))
        assert(!domains.contains("readme.md"))
    }
}
