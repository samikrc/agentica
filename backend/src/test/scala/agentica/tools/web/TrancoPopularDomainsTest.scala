package agentica.tools.web

import org.scalatest.funsuite.AnyFunSuite

/** Tests for the embedded Tranco popular-domain seed. */
class TrancoPopularDomainsTest extends AnyFunSuite
{
    test("embedded Tranco seed loads and matches canonical hosts") {
        assert(TrancoPopularDomains.isPopular("google.com"))
        assert(TrancoPopularDomains.isPopular("www.google.com"))
        assert(TrancoPopularDomains.isPopular("sec.gov"))
    }

    test("popular matching is exact and does not trust arbitrary subdomains") {
        assert(!TrancoPopularDomains.isPopular("docs.google.com"))
        assert(!TrancoPopularDomains.isPopular("not-in-the-seed.invalid"))
    }
}
