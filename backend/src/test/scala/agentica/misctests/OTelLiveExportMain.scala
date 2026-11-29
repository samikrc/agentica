package agentica.misctests

import agentica.observability.OTelService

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
        val tracer = OTelService.createTracer(endpoint)
        assert(tracer.isEnabled, "tracer must be live")

        val sessionId = "live-export-session"
        val runId     = "live-export-run"

        val runSpan  = tracer.startRunSpan(sessionId, runId, "live export smoke prompt")
        val iterSpan = tracer.startIterationSpan(runSpan, sessionId, runId, 1)

        val llmSpan = tracer.startLLMSpan(iterSpan, sessionId, runId, 1, "agentica", "smoke-model")
        llmSpan.setAttribute("gen_ai.usage.input_tokens", 120L)
        llmSpan.setAttribute("gen_ai.usage.output_tokens", 34L)
        llmSpan.end()

        val toolSpan = tracer.startToolSpan(iterSpan, sessionId, runId, 1, "files_search",
            agentica.observability.OTelTracer.hashArgs("""{"query":"smoke"}"""))
        toolSpan.setAttribute("tool.duration_ms", 12L)
        toolSpan.setAttribute("tool.status", "success")
        toolSpan.end()

        iterSpan.end()
        runSpan.setAttribute("status", "ok")
        runSpan.end()

        tracer.shutdown()  // closes provider — flushes the batch synchronously
        println("[OTelLiveExport] spans flushed; verify in Phoenix")
    }
}
