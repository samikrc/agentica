package agentica.observability

import io.opentelemetry.api.trace.{SpanKind, Tracer}
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.SdkTracerProvider

/**
 *  Live OpenTelemetry tracer emitting GenAI semantic spans to an OTLP collector.
 *  @param tracer         OpenTelemetry tracer instance.
 *  @param tracerProvider Underlying SDK tracer provider for lifecycle management.
 */
class LiveOTelTracer(
    val tracer:         Tracer,
    val tracerProvider: SdkTracerProvider
) extends OTelTracer
{
    override def isEnabled: Boolean = true

    /**
     *  Extracts or constructs the parent OpenTelemetry [[Context]] from an [[OTelSpan]].
     *  @param parent Parent span handle.
     *  @return Parent context for span builder chaining.
     */
    private def parentContext(parent: OTelSpan): Context = parent match
    {
        case l: LiveOTelSpan => Context.root().`with`(l.span)
        case _               => Context.root()
    }

    override def startRunSpan(sessionId: String, runId: String, userPrompt: String): OTelSpan =
    {
        val span = tracer.spanBuilder("agent_run")
            .setSpanKind(SpanKind.SERVER)
            .setAttribute("session_id", sessionId)
            .setAttribute("run_id", runId)
            .setAttribute("gen_ai.system", "agentica")
            .setAttribute("openinference.span.kind", "AGENT")
            .startSpan()
        new LiveOTelSpan(span)
    }

    override def startIterationSpan(parent: OTelSpan, sessionId: String, runId: String, iteration: Int): OTelSpan =
    {
        val span = tracer.spanBuilder(s"agent_iteration $iteration")
            .setParent(parentContext(parent))
            .setSpanKind(SpanKind.INTERNAL)
            .setAttribute("session_id", sessionId)
            .setAttribute("run_id", runId)
            .setAttribute("iteration", iteration.toLong)
            .setAttribute("openinference.span.kind", "CHAIN")
            .startSpan()
        new LiveOTelSpan(span)
    }

    override def startLLMSpan(
        parent:    OTelSpan,
        sessionId: String,
        runId:     String,
        iteration: Int,
        system:    String,
        model:     String
    ): OTelSpan =
    {
        val span = tracer.spanBuilder(s"chat $model")
            .setParent(parentContext(parent))
            .setSpanKind(SpanKind.CLIENT)
            .setAttribute("session_id", sessionId)
            .setAttribute("run_id", runId)
            .setAttribute("iteration", iteration.toLong)
            .setAttribute("gen_ai.system", system)
            .setAttribute("gen_ai.request.model", model)
            .setAttribute("gen_ai.operation.name", "chat")
            .setAttribute("openinference.span.kind", "LLM")
            .setAttribute("llm.model_name", model)
            .startSpan()
        new LiveOTelSpan(span)
    }

    override def startToolSpan(
        parent:    OTelSpan,
        sessionId: String,
        runId:     String,
        iteration: Int,
        toolName:  String,
        argsHash:  String
    ): OTelSpan =
    {
        val span = tracer.spanBuilder(s"tool $toolName")
            .setParent(parentContext(parent))
            .setSpanKind(SpanKind.INTERNAL)
            .setAttribute("session_id", sessionId)
            .setAttribute("run_id", runId)
            .setAttribute("iteration", iteration.toLong)
            .setAttribute("gen_ai.operation.name", "tool")
            .setAttribute("gen_ai.tool.name", toolName)
            .setAttribute("tool.name", toolName)
            .setAttribute("tool.args_hash", argsHash)
            .setAttribute("openinference.span.kind", "TOOL")
            .startSpan()
        new LiveOTelSpan(span)
    }

    override def shutdown(): Unit =
    {
        try tracerProvider.close()
        catch { case _: Throwable => () }
    }
}
