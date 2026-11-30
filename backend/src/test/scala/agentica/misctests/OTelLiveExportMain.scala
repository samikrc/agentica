package agentica.misctests

import agentica.observability.OTelService
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.context.Context

/**
 *  Live end-to-end smoke harness for OTLP export (AG-35).
 *  Emits a realistic agent span hierarchy (run → iteration → LLM + tool) through the
 *  production [[OTelService]] wiring against a real OTLP collector (Phoenix), then exits.
 *  Not a unit test — requires a live collector.
 *  Run with:
 *  {{{
 *  mvn test-compile exec:exec -Dexec.classpathScope=test \
 *    -Dexec.args="-classpath %classpath agentica.misctests.OTelLiveExportMain http://localhost:6006"
 *  }}}
 */
object OTelLiveExportMain
{
    /**
     *  Entry point: emits one full span hierarchy and flushes.
     *  @param args  `args(0)` optionally overrides the OTLP endpoint (default `http://localhost:6006`).
     */
    def main(args: Array[String]): Unit =
    {
        val endpoint = args.headOption.getOrElse("http://localhost:6006")
        println(s"[OTelLiveExport] exporting spans to $endpoint")
        val provider = OTelService.createProvider(endpoint)
        val tracer   = provider.get("agentica")

        val sessionId = "live-export-session"
        val runId     = "live-export-run"

        val runSpan = tracer.spanBuilder("agent_run")
            .setSpanKind(SpanKind.SERVER)
            .setAttribute("session_id", sessionId)
            .setAttribute("run_id", runId)
            .setAttribute("gen_ai.system", "agentica")
            .setAttribute("openinference.span.kind", "AGENT")
            .startSpan()

        val iterSpan = tracer.spanBuilder("agent_iteration 1")
            .setParent(runSpan.storeInContext(Context.root()))
            .setSpanKind(SpanKind.INTERNAL)
            .setAttribute("session_id", sessionId)
            .setAttribute("run_id", runId)
            .setAttribute("iteration", 1L)
            .setAttribute("openinference.span.kind", "CHAIN")
            .startSpan()

        val iterCtx = iterSpan.storeInContext(Context.root())

        val llmSpan = tracer.spanBuilder("chat smoke-model")
            .setParent(iterCtx)
            .setSpanKind(SpanKind.CLIENT)
            .setAttribute("session_id", sessionId)
            .setAttribute("run_id", runId)
            .setAttribute("gen_ai.system", "agentica")
            .setAttribute("gen_ai.request.model", "smoke-model")
            .setAttribute("gen_ai.operation.name", "chat")
            .setAttribute("openinference.span.kind", "LLM")
            .startSpan()
        llmSpan.setAttribute("gen_ai.usage.input_tokens", 120L)
        llmSpan.setAttribute("gen_ai.usage.output_tokens", 34L)
        llmSpan.end()

        val toolSpan = tracer.spanBuilder("tool files_search")
            .setParent(iterCtx)
            .setSpanKind(SpanKind.INTERNAL)
            .setAttribute("session_id", sessionId)
            .setAttribute("run_id", runId)
            .setAttribute("gen_ai.operation.name", "tool")
            .setAttribute("gen_ai.tool.name", "files_search")
            .setAttribute("tool.name", "files_search")
            .setAttribute("tool.args_hash", OTelService.hashArgs("""{"query":"smoke"}"""))
            .setAttribute("openinference.span.kind", "TOOL")
            .startSpan()
        toolSpan.setAttribute("tool.duration_ms", 12L)
        toolSpan.setAttribute("tool.status", "success")
        toolSpan.end()

        iterSpan.end()
        runSpan.setAttribute("status", "ok")
        runSpan.end()

        provider.close()  // closes provider — flushes the batch synchronously
        println("[OTelLiveExport] spans flushed; verify in Phoenix")
    }
}
