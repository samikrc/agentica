package agentica.observability

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.{SpanKind, StatusCode}
import io.opentelemetry.context.Context
import org.scalatest.funsuite.AnyFunSuite

/** Tests for [[OTelService]] and the no-op tracer path used when export is disabled. */
class OTelServiceTest extends AnyFunSuite
{
    test("hashArgs computes compact hex SHA-256 for non-empty arguments") {
        assert(OTelService.hashArgs(null) == "empty")
        assert(OTelService.hashArgs("") == "empty")
        assert(OTelService.hashArgs("   ") == "empty")
        assert(OTelService.hashArgs("{}") == "empty")

        val hash1 = OTelService.hashArgs("""{"query":"revenue 2024"}""")
        val hash2 = OTelService.hashArgs("""{"query":"revenue 2024"}""")
        val hash3 = OTelService.hashArgs("""{"query":"different"}""")

        assert(hash1.length == 16)
        assert(hash1 == hash2)
        assert(hash1 != hash3)
        assert(hash1.matches("^[0-9a-f]{16}$"))
    }

    test("no-op tracer (export disabled path) is zero-cost and safe to invoke") {
        // When AGENTICA_OTLP is unset, AgentLoop receives exactly this tracer —
        // every span operation used by the instrumentation must be a safe no-op.
        val tracer = OpenTelemetry.noop().getTracer("test")

        val runSpan = tracer.spanBuilder("agent_run")
            .setSpanKind(SpanKind.SERVER)
            .setAttribute("session_id", "sess-1")
            .startSpan()
        val iterSpan = tracer.spanBuilder("agent_iteration 1")
            .setParent(runSpan.storeInContext(Context.root()))
            .startSpan()
        val llmSpan = tracer.spanBuilder("chat model")
            .setParent(iterSpan.storeInContext(Context.root()))
            .startSpan()

        llmSpan.setAttribute("gen_ai.usage.input_tokens", 100L)
        llmSpan.recordException(new RuntimeException("failed"))
        llmSpan.setStatus(StatusCode.ERROR, "failed")
        llmSpan.end()

        iterSpan.end()
        runSpan.end()

        // No assertions on output — the contract is that nothing throws and nothing exports.
        assert(!runSpan.getSpanContext.isValid, "no-op spans must carry an invalid span context")
    }

    test("createProvider builds exporters for both HTTP and gRPC endpoints without connecting") {
        // Exporters connect lazily, so construction must succeed with nothing listening.
        val httpProvider = OTelService.createProvider("http://localhost:4318")
        httpProvider.close()

        val grpcProvider = OTelService.createProvider("http://localhost:4317")
        grpcProvider.close()
    }
}
