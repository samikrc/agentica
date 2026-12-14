package agentica.agent

import agentica.llm.LLMResponse
import agentica.session.RunStore
import agentica.testutil.{ScriptedLLMProvider, ScriptedResponse}
import agentica.observability.TokenAccounting
import org.scalatest.funsuite.AnyFunSuite

/**
 *  Unit tests for first-turn session-title generation.
 */
class SessionTitleGeneratorTest extends AnyFunSuite
{
    /** Token accounting stub that counts title-call records without a database. */
    private class RecordingAccounting extends TokenAccounting(new RunStore())
    {
        var records: Int = 0

        override def record(traceId: String, sessionId: String, usage: agentica.observability.LLMCallUsage): Unit =
        {
            records += 1
        }
    }

    test("canReplace accepts only default session titles") {
        val generator = new SessionTitleGenerator(
            () => new ScriptedLLMProvider(List.empty[ScriptedResponse]),
            new RecordingAccounting
        )

        assert(generator.canReplace("New Session"))
        assert(generator.canReplace("Session 2024-01-01 12:00:00"))
        assert(generator.canReplace("Session 123"))
        assert(generator.canReplace("  Session 2024-01-01 12:00:00  "))
        assert(!generator.canReplace("Custom Title"))
        assert(!generator.canReplace("Session"))
        assert(!generator.canReplace(""))
    }

    test("generate uses a tool-free LLM call and cleans the title") {
        val provider = new ScriptedLLMProvider(List(
            ScriptedResponse("Title: \"**Quarterly Revenue Analysis.**\"")
        ))
        val accounting = new RecordingAccounting
        val generator = new SessionTitleGenerator(
            () => provider,
            accounting
        )

        val title = generator.generate("What is revenue?", "Revenue grew 12%.", "s1", "t1")

        assert(title == "Quarterly Revenue Analysis", s"unexpected cleaned title: '$title'")
        assert(provider.recordedTools.size == 1)
        assert(provider.recordedTools.head.isEmpty, "title call must advertise no tools")
        assert(provider.recordedInputs.head.exists(_.content.contains("User question:")))
        assert(provider.recordedInputs.head.exists(_.content.contains("Assistant answer:")))
        assert(accounting.records == 1, "title call must be recorded for token accounting")
        assert(provider.recordedOptions.head.reasoningEffort.contains("none"),
            "title call must force reasoning_effort=none")
    }

    test("generate caps titles at seven words") {
        val provider = new ScriptedLLMProvider(List(
            ScriptedResponse("One Two Three Four Five Six Seven Eight Nine")
        ))
        val generator = new SessionTitleGenerator(
            () => provider,
            new RecordingAccounting
        )

        assert(generator.generate("q", "a", "s1", "t1") == "One Two Three Four Five Six Seven")
    }

    test("generate falls back to the assistant heading when the title call fails") {
        val provider = new ScriptedLLMProvider(List.empty[ScriptedResponse])
        val accounting = new RecordingAccounting
        val generator = new SessionTitleGenerator(
            () => provider,
            accounting
        )

        val title = generator.generate(
            "Help me with files",
            "## File Summary\nHere's the summary.",
            "s1",
            "t1"
        )

        assert(title == "File Summary")
        assert(accounting.records == 0, "failed title call must not record usage")
    }

    test("generate falls back to the user text when the model returns empty output") {
        val provider = new ScriptedLLMProvider(List(ScriptedResponse("   ")))
        val generator = new SessionTitleGenerator(
            () => provider,
            new RecordingAccounting
        )

        assert(generator.generate("Analyze the data", "Here is the analysis.", "s1", "t1") ==
            "Analyze the data")
    }
}
