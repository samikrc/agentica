package agentica.agent

import agentica.session.{Message, MessageRole, Session}
import org.scalatest.funsuite.AnyFunSuite

/**
 *  Unit tests for [[ContextManager]].
 *  Covers token-budget windowing (newest-first dropping, priority order)
 *  and the legacy single-argument overload.
 */
class ContextManagerTest extends AnyFunSuite
{

    private val traceId = "test-trace"

    private val session = Session(
        id        = "s1",
        title     = "Test",
        createdAt = "",
        updatedAt = "",
        model     = "test-model",
        rootPath  = Some("/workspace")
    )

    /** Creates a compact message fixture for context-assembly tests. */
    private def msg(role: MessageRole, content: String): Message =
        Message(id = "", sessionId = "s1", role = role, content = content, timestamp = "")

    private val userMsg = msg(MessageRole.User, "What files are here?")

    // ── Full-budget: all history fits ─────────────────────────────────────────

    test("all history included when budget is not exceeded") {
        val history = List(
            msg(MessageRole.User,      "Hello"),       // ~5 chars → 1 token
            msg(MessageRole.Assistant, "Hi there")    // ~8 chars → 2 tokens
        )
        val result = ContextManager.assemble(history, userMsg, session,
            contextBudgetTokens = 10000, traceId = traceId)

        // system prompt + both history messages + userMsg
        assert(result.head.role == MessageRole.System)
        val roles = result.map(_.role)
        assert(roles.count(_ == MessageRole.User)      >= 2)  // history user + userMsg
        assert(roles.count(_ == MessageRole.Assistant) == 1)
        assert(result.last == userMsg)
    }

    // ── Budget windowing: oldest dropped ─────────────────────────────────────

    test("oldest messages dropped when budget is tight") {
        // Each message content is 40 chars → ~10 tokens each
        val old1   = msg(MessageRole.User,      "A" * 40)
        val old2   = msg(MessageRole.Assistant, "B" * 40)
        val recent = msg(MessageRole.User,      "C" * 40)

        val history = List(old1, old2, recent)

        // Budget of 15 tokens fits only ~1.5 messages; newest-first means recent is kept
        val result = ContextManager.assemble(history, userMsg, session,
            contextBudgetTokens = 15, traceId = traceId)

        val contents = result.map(_.content)
        assert(!contents.contains(old1.content), "oldest message should be dropped")
        assert(contents.contains(recent.content), "most recent history message must be kept")
        assert(result.last == userMsg, "userMsg must always be last")
    }

    test("userMsg is always included regardless of zero budget") {
        val history = List(msg(MessageRole.User, "X" * 400))
        val result  = ContextManager.assemble(history, userMsg, session,
            contextBudgetTokens = 0, traceId = traceId)

        assert(result.last == userMsg)
        assert(result.head.role == MessageRole.System)
    }

    test("system prompt is always the first message") {
        val result = ContextManager.assemble(Nil, userMsg, session,
            contextBudgetTokens = 1000, traceId = traceId)
        assert(result.head.role == MessageRole.System)
    }

    test("system prompt carries the document citation composition contract") {
        val result = ContextManager.assemble(Nil, userMsg, session,
            contextBudgetTokens = 1000, traceId = traceId)
        assert(result.head.content.contains("Weave citations naturally into the prose"),
            "the model-visible prompt must require natural inline citations")
        assert(result.head.content.contains("Based on (Report.pdf, page 8)"),
            "the model-visible prompt must show a concrete inline citation example")
        assert(result.head.content.contains("Never create a separate \"Citations:\""),
            "the model-visible prompt must forbid separate citation sections")
        assert(result.head.content.contains("never the .md conversion path"),
            "the model-visible prompt must forbid citing conversion artifacts")
        assert(result.head.content.contains("Do not include conversational preamble or apologies"),
            "the model-visible prompt must suppress retry preamble")
    }

    test("skill index is substituted into the system prompt") {
        try
        {
            ContextManager.applySkillIndex("- meeting-notes: Summarize meetings")
            val result = ContextManager.assemble(Nil, userMsg, session,
                contextBudgetTokens = 1000, traceId = traceId)
            assert(result.head.content.contains("- meeting-notes: Summarize meetings"))
            assert(!result.head.content.contains("{{SKILL_INDEX}}"))
        }
        finally ContextManager.applySkillIndex("No skills installed.")
    }

    test("history kept in chronological order after windowing") {
        val h1 = msg(MessageRole.User,      "first")
        val h2 = msg(MessageRole.Assistant, "second")
        val h3 = msg(MessageRole.User,      "third")

        val result = ContextManager.assemble(List(h1, h2, h3), userMsg, session,
            contextBudgetTokens = 10000, traceId = traceId)

        val contentOrder = result.map(_.content)
        val h1Idx = contentOrder.indexOf(h1.content)
        val h2Idx = contentOrder.indexOf(h2.content)
        val h3Idx = contentOrder.indexOf(h3.content)
        assert(h1Idx < h2Idx && h2Idx < h3Idx, "history must remain in chronological order")
        assert(h3Idx < contentOrder.indexOf(userMsg.content), "history before userMsg")
    }

    // ── KV-cache prefix stability ─────────────────────────────────────────────

    test("volatile environment values are confined to the prompt tail") {
        val otherSession = session.copy[scalasql.core.Sc](id = "s2", rootPath = Some("/a/different/workspace"))
        val a = ContextManager.assemble(Nil, userMsg, session, contextBudgetTokens = 10000, traceId = traceId)
        val b = ContextManager.assemble(Nil, userMsg, otherSession, contextBudgetTokens = 10000, traceId = traceId)

        val pa     = a.head.content
        val pb     = b.head.content
        val common = pa.zip(pb).takeWhile { case (x, y) => x == y }.length

        assert(common > pa.length * 0.9,
            s"workspace-dependent text must sit at the tail; only $common of ${pa.length} chars shared")
        assert(pa.indexOf("Workspace:") > pa.length / 2,
            "workspace path must be in the trailing environment block")
        assert(pa.indexOf("Today:") > pa.length / 2,
            "current date must be in the trailing environment block")
    }

    // ── Legacy overload ───────────────────────────────────────────────────────

    test("legacy single-arg assemble prepends system prompt") {
        val history = List(msg(MessageRole.User, "hi"), msg(MessageRole.Assistant, "hello"))
        val result  = ContextManager.assemble(history)
        assert(result.head.role == MessageRole.System)
        assert(result.tail == history)
    }
}
