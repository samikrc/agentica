package agentica.observability

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.`export`.SimpleSpanProcessor
import org.scalatest.funsuite.AnyFunSuite
import scala.jdk.CollectionConverters.*

/** Tests for [[OTelTracer]], [[OTelSpan]], GenAI semantic attributes, and span hierarchy. */
class OTelTracerTest extends AnyFunSuite
{
    test("hashArgs computes compact hex SHA-256 for non-empty arguments") {
        assert(OTelTracer.hashArgs(null) == "empty")
        assert(OTelTracer.hashArgs("") == "empty")
        assert(OTelTracer.hashArgs("   ") == "empty")
        assert(OTelTracer.hashArgs("{}") == "empty")

        val hash1 = OTelTracer.hashArgs("""{"query":"revenue 2024"}""")
        val hash2 = OTelTracer.hashArgs("""{"query":"revenue 2024"}""")
        val hash3 = OTelTracer.hashArgs("""{"query":"different"}""")

        assert(hash1.length == 16)
        assert(hash1 == hash2)
        assert(hash1 != hash3)
        assert(hash1.matches("^[0-9a-f]{16}$"))
    }

    test("NoOpOTelTracer is zero-cost and safe to invoke") {
        val tracer = NoOpOTelTracer
        assert(!tracer.isEnabled)

        val runSpan  = tracer.startRunSpan("sess-1", "run-1", "prompt")
        val iterSpan = tracer.startIterationSpan(runSpan, "sess-1", "run-1", 1)
        val llmSpan  = tracer.startLLMSpan(iterSpan, "sess-1", "run-1", 1, "agentica", "model")
        val toolSpan = tracer.startToolSpan(iterSpan, "sess-1", "run-1", 1, "files_list", "empty")

        llmSpan.setAttribute("gen_ai.usage.input_tokens", 100L)
        llmSpan.recordError("failed")
        llmSpan.end()

        toolSpan.setAttribute("tool.duration_ms", 50L)
        toolSpan.end()

        iterSpan.end()
        runSpan.end()
        tracer.shutdown()
    }

    test("LiveOTelTracer exports full GenAI span hierarchy with mandatory session and run attributes") {
        val exporter = InMemorySpanExporter.create()
        val tracerProvider = SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
            .build()
        val tracer = new LiveOTelTracer(tracerProvider.get("test"), tracerProvider)

        assert(tracer.isEnabled)

        val sessionId = "session-test-uuid"
        val runId     = "run-test-uuid"

        val runSpan = tracer.startRunSpan(sessionId, runId, "What was the Q3 revenue?")
        val iterSpan = tracer.startIterationSpan(runSpan, sessionId, runId, 1)

        val llmSpan = tracer.startLLMSpan(iterSpan, sessionId, runId, 1, "openai", "ministral-3-14b")
        llmSpan.setAttribute("gen_ai.usage.input_tokens", 450L)
        llmSpan.setAttribute("gen_ai.usage.output_tokens", 42L)
        llmSpan.setAttribute("gen_ai.usage.total_tokens", 492L)
        llmSpan.setAttribute("gen_ai.response.finish_reasons", "tool_calls")
        llmSpan.setAttribute("llm.token_count.prompt", 450L)
        llmSpan.setAttribute("llm.token_count.completion", 42L)
        llmSpan.end()

        val toolSpan = tracer.startToolSpan(iterSpan, sessionId, runId, 1, "files_search", "a1b2c3d4e5f60718")
        toolSpan.setAttribute("tool.duration_ms", 35L)
        toolSpan.setAttribute("tool.status", "success")
        toolSpan.end()

        iterSpan.end()
        runSpan.setAttribute("status", "ok")
        runSpan.end()

        val finishedSpans = exporter.getFinishedSpanItems.asScala.toList
        assert(finishedSpans.length == 4)

        // Find each span by name
        val runSpanData  = finishedSpans.find(_.getName == "agent_run").get
        val iterSpanData = finishedSpans.find(_.getName == "agent_iteration 1").get
        val llmSpanData  = finishedSpans.find(_.getName == "chat ministral-3-14b").get
        val toolSpanData = finishedSpans.find(_.getName == "tool files_search").get

        // Verify mandatory attributes on every span
        for (span <- List(runSpanData, iterSpanData, llmSpanData, toolSpanData)) {
            val attrs = span.getAttributes
            assert(attrs.get(AttributeKey.stringKey("session_id")) == sessionId,
                s"Missing or incorrect session_id on span ${span.getName}")
            assert(attrs.get(AttributeKey.stringKey("run_id")) == runId,
                s"Missing or incorrect run_id on span ${span.getName}")
        }

        // Verify parent-child hierarchy
        assert(!runSpanData.getParentSpanContext.isValid, "Root span must not have a valid parent")
        assert(iterSpanData.getParentSpanId == runSpanData.getSpanId, "Iteration span must be child of Run span")
        assert(llmSpanData.getParentSpanId == iterSpanData.getSpanId, "LLM span must be child of Iteration span")
        assert(toolSpanData.getParentSpanId == iterSpanData.getSpanId, "Tool span must be child of Iteration span")

        // Verify GenAI & OpenInference semantic attributes
        assert(llmSpanData.getAttributes.get(AttributeKey.stringKey("gen_ai.system")) == "openai")
        assert(llmSpanData.getAttributes.get(AttributeKey.stringKey("gen_ai.request.model")) == "ministral-3-14b")
        assert(llmSpanData.getAttributes.get(AttributeKey.longKey("gen_ai.usage.input_tokens")) == 450L)
        assert(llmSpanData.getAttributes.get(AttributeKey.longKey("gen_ai.usage.output_tokens")) == 42L)
        assert(llmSpanData.getAttributes.get(AttributeKey.stringKey("openinference.span.kind")) == "LLM")

        assert(toolSpanData.getAttributes.get(AttributeKey.stringKey("tool.name")) == "files_search")
        assert(toolSpanData.getAttributes.get(AttributeKey.stringKey("tool.args_hash")) == "a1b2c3d4e5f60718")
        assert(toolSpanData.getAttributes.get(AttributeKey.stringKey("tool.status")) == "success")
        assert(toolSpanData.getAttributes.get(AttributeKey.stringKey("openinference.span.kind")) == "TOOL")

        assert(iterSpanData.getAttributes.get(AttributeKey.longKey("iteration")) == 1L)
        assert(iterSpanData.getAttributes.get(AttributeKey.stringKey("openinference.span.kind")) == "CHAIN")

        assert(runSpanData.getAttributes.get(AttributeKey.stringKey("openinference.span.kind")) == "AGENT")

        tracer.shutdown()
    }

    test("OTelService creates tracers for both HTTP and gRPC endpoints") {
        val httpTracer = OTelService.createTracer("http://localhost:4318")
        assert(httpTracer.isEnabled)
        httpTracer.shutdown()

        val grpcTracer = OTelService.createTracer("http://localhost:4317")
        assert(grpcTracer.isEnabled)
        grpcTracer.shutdown()
    }
}
