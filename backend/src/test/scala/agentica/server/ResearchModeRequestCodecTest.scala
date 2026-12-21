package agentica.server

import org.scalatest.funsuite.AnyFunSuite

/** Tests for the research-mode HTTP wire format. */
class ResearchModeRequestCodecTest extends AnyFunSuite
{
    test("valid boolean bodies parse") {
        assert(ResearchModeRequestCodec.parse("""{"enabled":true}""").contains(true))
        assert(ResearchModeRequestCodec.parse("""{"enabled":false}""").contains(false))
    }

    test("extra fields do not affect the required boolean") {
        assert(ResearchModeRequestCodec.parse("""{"enabled":true,"other":1}""").contains(true))
    }

    test("malformed JSON is rejected") {
        assert(ResearchModeRequestCodec.parse("""{"enabled":true""").isEmpty)
        assert(ResearchModeRequestCodec.parse("not-json").isEmpty)
    }

    test("non-object bodies are rejected") {
        assert(ResearchModeRequestCodec.parse("[]").isEmpty)
        assert(ResearchModeRequestCodec.parse("true").isEmpty)
        assert(ResearchModeRequestCodec.parse("null").isEmpty)
    }

    test("missing or non-boolean enabled values are rejected") {
        assert(ResearchModeRequestCodec.parse("{}").isEmpty)
        assert(ResearchModeRequestCodec.parse("""{"enabled":"true"}""").isEmpty)
        assert(ResearchModeRequestCodec.parse("""{"enabled":1}""").isEmpty)
        assert(ResearchModeRequestCodec.parse("""{"enabled":null}""").isEmpty)
    }
}
