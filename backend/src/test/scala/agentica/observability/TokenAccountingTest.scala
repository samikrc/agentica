package agentica.observability

import agentica.llm.{LLMResponse, VisionResult}
import agentica.session.{RunStore, TokenUsage}
import org.scalatest.funsuite.AnyFunSuite
import scala.collection.mutable.ListBuffer

/**
 *  Unit tests for [[TokenAccounting]] and the [[LLMCallUsage]] constructors.
 *  Uses a recording [[RunStore]] stub so no database is required.
 */
class TokenAccountingTest extends AnyFunSuite
{
    /** RunStore stub capturing inserted rows. */
    private class RecordingRunStore extends RunStore()
    {
        val rows: ListBuffer[TokenUsage] = ListBuffer.empty
        override def insertTokenUsage(u: TokenUsage): Unit = rows += u
    }

    /** Builds an accounting sink over a fresh recording store. */
    private def withAccounting(f: (TokenAccounting, RecordingRunStore) => Unit): Unit =
    {
        val store = RecordingRunStore()
        f(TokenAccounting(store), store)
    }

    test("chat usage is recorded with kind chat and reported counts") {
        withAccounting { (accounting, store) =>
            accounting.record("trace-1", "sess-1", LLMCallUsage.chat(
                LLMResponse("gpt-4", 100, 50, 1200L)))
            val row = store.rows.head
            assert(row.kind == "chat")
            assert(row.tool.isEmpty)
            assert(row.model == "gpt-4")
            assert(row.promptTokens.contains(100))
            assert(row.completionTokens.contains(50))
            assert(row.latencyMs == 1200L)
            assert(row.traceId == "trace-1")
            assert(row.sessionId == "sess-1")
        }
    }

    test("vision usage keeps unreported counts absent and records tool and kind") {
        withAccounting { (accounting, store) =>
            accounting.record("trace-2", "sess-1", LLMCallUsage.vision(
                "files_read_pdf_to_markdown", "qwen-vl", 3, VisionResult("# Page", None, None, 800L)))
            val row = store.rows.head
            assert(row.kind == "vision")
            assert(row.tool == "files_read_pdf_to_markdown")
            assert(row.model == "qwen-vl")
            assert(row.promptTokens.isEmpty, "unreported prompt tokens must stay None")
            assert(row.completionTokens.isEmpty, "unreported completion tokens must stay None")
            assert(row.latencyMs == 800L)
        }
    }

    test("vision usage records reported counts verbatim") {
        withAccounting { (accounting, store) =>
            accounting.record("trace-3", "sess-1", LLMCallUsage.vision(
                "files_read_pptx_to_markdown", "qwen-vl", 1,
                VisionResult("slide", Some(1420), Some(115), 3100L, Some("stop"))))
            val row = store.rows.head
            assert(row.promptTokens.contains(1420))
            assert(row.completionTokens.contains(115))
        }
    }

    test("a reported zero stays distinct from an unreported count") {
        withAccounting { (accounting, store) =>
            accounting.record("trace-4", "sess-1", LLMCallUsage.vision(
                "files_read_docx_to_markdown", "qwen-vl", 2, VisionResult("page", Some(0), None, 10L)))
            val row = store.rows.head
            assert(row.promptTokens.contains(0))
            assert(row.completionTokens.isEmpty)
        }
    }

    test("LLMCallKind round-trips through its persisted value") {
        assert(LLMCallKind.Chat.value == "chat")
        assert(LLMCallKind.Vision.value == "vision")
        assert(LLMCallKind.fromValue("vision").contains(LLMCallKind.Vision))
        assert(LLMCallKind.fromValue("bogus").isEmpty)
    }
}
