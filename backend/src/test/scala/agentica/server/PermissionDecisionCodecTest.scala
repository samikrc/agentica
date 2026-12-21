package agentica.server

import agentica.permissions.{GrantDecision, GrantTTL, PermissionTargetDecision}
import org.scalatest.funsuite.AnyFunSuite

/** Tests for the permission-decision HTTP wire format. */
class PermissionDecisionCodecTest extends AnyFunSuite
{
    test("legacy granted body preserves TTL and path prefix") {
        val decision = PermissionDecisionCodec.parse(ujson.read(
            """{"requestId":"r","decision":"granted","ttl":"ForSession","pathPrefix":"/workspace"}"""
        ))
        assert(decision == GrantDecision.Granted(GrantTTL.ForSession, Some("/workspace")))
    }

    test("legacy denied body denies the request") {
        val decision = PermissionDecisionCodec.parse(ujson.read(
            """{"requestId":"r","decision":"denied","ttl":"Always"}"""
        ))
        assert(decision == GrantDecision.Denied)
    }

    test("per-target body preserves valid decisions and rejects malformed TTLs") {
        val decision = PermissionDecisionCodec.parse(ujson.read(
            """{"requestId":"r","decision":"targets","targets":[
              {"key":"https://example.com/","ttl":"ForSession"},
              {"key":"downloads","ttl":"Once"},
              {"key":"invalid","ttl":"Never"},
              {"ttl":"Once"},
              "not-an-object"
            ]}"""
        ))
        assert(decision == GrantDecision.PerTarget(List(
            PermissionTargetDecision("https://example.com/", Some(GrantTTL.ForSession)),
            PermissionTargetDecision("downloads", Some(GrantTTL.Once)),
            PermissionTargetDecision("invalid", None)
        )))
    }

    test("null targets deny every target") {
        val decision = PermissionDecisionCodec.parse(ujson.read(
            """{"requestId":"r","decision":"targets","targets":null}"""
        ))
        assert(decision == GrantDecision.PerTarget(Nil))
    }

    test("explicit denial wins over a targets array") {
        val decision = PermissionDecisionCodec.parse(ujson.read(
            """{"requestId":"r","decision":"denied","targets":[{"key":"downloads","ttl":"Always"}]}"""
        ))
        assert(decision == GrantDecision.Denied)
    }

    test("non-object bodies fail closed") {
        assert(PermissionDecisionCodec.parse(ujson.read("[]")) == GrantDecision.Denied)
        assert(PermissionDecisionCodec.parse(ujson.read("\"denied\"")) == GrantDecision.Denied)
    }
}
