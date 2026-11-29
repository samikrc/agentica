package agentica.observability

/**
 *  Zero-cost no-op implementation of [[OTelTracer]] used when `AGENTICA_OTLP` is unset.
 */
object NoOpOTelTracer extends OTelTracer
{
    override def isEnabled: Boolean = false

    override def startRunSpan(sessionId: String, runId: String, userPrompt: String): OTelSpan = NoOpOTelSpan

    override def startIterationSpan(parent: OTelSpan, sessionId: String, runId: String, iteration: Int): OTelSpan = NoOpOTelSpan

    override def startLLMSpan(
        parent:    OTelSpan,
        sessionId: String,
        runId:     String,
        iteration: Int,
        system:    String,
        model:     String
    ): OTelSpan = NoOpOTelSpan

    override def startToolSpan(
        parent:    OTelSpan,
        sessionId: String,
        runId:     String,
        iteration: Int,
        toolName:  String,
        argsHash:  String
    ): OTelSpan = NoOpOTelSpan

    override def shutdown(): Unit = ()
}
