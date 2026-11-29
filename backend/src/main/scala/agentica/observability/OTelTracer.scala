package agentica.observability

/**
 *  High-level agent tracing abstraction mapping execution events to GenAI semantic spans.
 */
trait OTelTracer
{
    /**
     *  Whether live OTLP tracing is enabled.
     *  @return `true` if export is active, `false` if running with zero-cost no-op tracer.
     */
    def isEnabled: Boolean

    /**
     *  Starts a root span for a user run / turn.
     *  @param sessionId    Session identifier.
     *  @param runId        Run identifier.
     *  @param userPrompt   User prompt text.
     *  @return Started [[OTelSpan]].
     */
    def startRunSpan(sessionId: String, runId: String, userPrompt: String): OTelSpan

    /**
     *  Starts a child span for an agent loop iteration.
     *  @param parent       Parent span (typically the run span).
     *  @param sessionId    Session identifier.
     *  @param runId        Run identifier.
     *  @param iteration    1-based iteration counter.
     *  @return Started [[OTelSpan]].
     */
    def startIterationSpan(parent: OTelSpan, sessionId: String, runId: String, iteration: Int): OTelSpan

    /**
     *  Starts a span for an LLM / model invocation.
     *  @param parent       Parent span (typically the iteration span).
     *  @param sessionId    Session identifier.
     *  @param runId        Run identifier.
     *  @param iteration    1-based iteration counter.
     *  @param system       System name (e.g. `"openai"`, `"ollama"`).
     *  @param model        Model identifier.
     *  @return Started [[OTelSpan]].
     */
    def startLLMSpan(
        parent:    OTelSpan,
        sessionId: String,
        runId:     String,
        iteration: Int,
        system:    String,
        model:     String
    ): OTelSpan

    /**
     *  Starts a span for a tool execution.
     *  @param parent       Parent span (typically the iteration span).
     *  @param sessionId    Session identifier.
     *  @param runId        Run identifier.
     *  @param iteration    1-based iteration counter.
     *  @param toolName     Tool identifier.
     *  @param argsHash     Compact privacy-preserving hash of input arguments.
     *  @return Started [[OTelSpan]].
     */
    def startToolSpan(
        parent:    OTelSpan,
        sessionId: String,
        runId:     String,
        iteration: Int,
        toolName:  String,
        argsHash:  String
    ): OTelSpan

    /**
     *  Flushes pending spans and releases exporter resources.
     */
    def shutdown(): Unit
}

/**
 *  Companion object providing hashing utilities for trace attributes.
 */
object OTelTracer
{
    /**
     *  Computes a privacy-preserving 16-character hex SHA-256 hash of tool argument JSON.
     *  Ensures arguments are correlated in traces without exposing sensitive document content.
     *  @param argsJson Tool arguments JSON string.
     *  @return Hex hash string or `"empty"` if arguments are blank.
     */
    def hashArgs(argsJson: String): String =
    {
        if (argsJson == null || argsJson.trim.isEmpty || argsJson == "{}") "empty"
        else
        {
            val md    = java.security.MessageDigest.getInstance("SHA-256")
            val bytes = md.digest(argsJson.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            bytes.take(8).map("%02x".format(_)).mkString
        }
    }
}
