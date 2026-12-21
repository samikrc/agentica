package agentica.tools.web

import org.scalatest.funsuite.AnyFunSuite
import java.net.URI

/** Tests for URL parser agreement and SSRF address classification. */
class WebFetchClientTest extends AnyFunSuite
{
    test("canonicalTarget rejects ambiguous and non-canonical hosts") {
        val cases = List(
            "backslash trick" -> "http://127.0.0.1\\@evil.com/",
            "userinfo" -> "http://a@127.0.0.1/",
            "percent-encoded authority" -> "http://example.com%2f@evil.com/",
            "short numeric form" -> "http://127.1/",
            "decimal IPv4" -> "http://2130706433/",
            "hex IPv4" -> "http://0x7f000001/",
            "octal IPv4" -> "http://0177.0.0.1/",
            "empty host" -> "http:///x"
        )
        cases.foreach { case (name, raw) =>
            assert(WebFetchClient.canonicalTarget(raw).isLeft, s"expected rejection for $name")
        }
    }

    test("canonicalTarget normalizes parser-agreed hosts and preserves raw encoding") {
        assert(
            WebFetchClient.canonicalTarget("HTTP://EXAMPLE.com.:8080/a%2Fb?q=x%2Fy").map(_.toString) ==
                Right("http://example.com:8080/a%2Fb?q=x%2Fy")
        )
        assert(
            WebFetchClient.canonicalTarget("http://[::1]:8080/x").map(_.toString) ==
                Right("http://[::1]:8080/x")
        )
        assert(WebFetchClient.canonicalTarget("http://127.0.0.1/").isRight)
    }

    test("URLGuard validates and returns the canonical URI") {
        val guard = URLGuard(allowPrivateAddresses = true)
        assert(
            guard.validate(URI.create("HTTP://EXAMPLE.com.:8080/x")).map(_.toString) ==
                Right("http://example.com:8080/x")
        )
    }

    test("URLGuard blocks explicit IPv4 and embedded-IPv4 ranges") {
        val blocked = List(
            "http://0.0.0.1/",
            "http://10.0.0.1/",
            "http://100.64.0.1/",
            "http://100.100.100.200/",
            "http://127.0.0.1/",
            "http://169.254.169.254/",
            "http://172.16.0.1/",
            "http://192.0.0.1/",
            "http://192.0.2.1/",
            "http://192.88.99.1/",
            "http://192.168.1.1/",
            "http://198.18.0.1/",
            "http://198.51.100.1/",
            "http://203.0.113.1/",
            "http://224.0.0.1/",
            "http://240.0.0.1/",
            "http://255.255.255.255/",
            "http://[::]/",
            "http://[::1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://[64:ff9b::127.0.0.1]/",
            "http://[2002:7f00:1::]/",
            "http://[::127.0.0.1]/",
            "http://[100::1]/",
            "http://[2001::1]/",
            "http://[2001:10::1]/",
            "http://[2001:20::1]/",
            "http://[2001:db8::1]/",
            "http://[3fff::1]/",
            "http://[5f00::1]/",
            "http://[64:ff9b:1::1]/",
            "http://[fc00::1]/",
            "http://[fe80::1]/",
            "http://[fec0::1]/",
            "http://[ff02::1]/"
        )
        val guard = URLGuard()
        blocked.foreach { raw =>
            assert(guard.validate(URI.create(raw)).isLeft, s"expected blocked address: $raw")
        }
    }

    test("URLGuard allows public addresses and documented anycast exceptions") {
        val allowed = List(
            "http://8.8.8.8/",
            "http://1.1.1.1/",
            "http://192.0.0.9/",
            "http://192.0.0.10/",
            "http://[2606:4700:4700::1111]/",
            "http://[2001:4860:4860::8888]/",
            "http://[64:ff9b::808:808]/",
            "http://[2002:808:808::]/",
            "http://[::ffff:808:808]/"
        )
        val guard = URLGuard()
        allowed.foreach { raw =>
            assert(guard.validate(URI.create(raw)).isRight, s"expected allowed address: $raw")
        }
    }

    test("URLGuard blocks explicit metadata host literals") {
        val guard = URLGuard()
        List(
            "http://metadata.google.internal/",
            "http://metadata.google.com/",
            "http://metadata.azure.com/"
        ).foreach { raw =>
            assert(guard.validate(URI.create(raw)).isLeft, s"expected blocked metadata host: $raw")
        }
    }
}
