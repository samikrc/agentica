package agentica.observability

import agentica.session.{RunStore, TokenUsage}
import java.time.Instant
import java.util.UUID

/**
 *  Records per-LLM-call token and latency data into the token_usage table.
 *  Also emits a structured log line via [[TraceLogger]] for real-time observability.
 *
 *  Every caller records through [[record]], regardless of call shape: build an
 *  [[LLMCallUsage]] with the appropriate constructor ([[LLMCallUsage.chat]],
 *  [[LLMCallUsage.vision]], or a future one) and hand it over. Adding a new kind of
 *  billable call therefore needs no change here.
 *
 *  @param runStore  Persistence layer used to insert [[TokenUsage]] rows.
 */
class TokenAccounting(runStore: RunStore)
{
    /**
     *  Persists one LLM call's usage and emits a structured completion log event.
     *
     *  @param traceId    Trace identifier for the agent turn.
     *  @param sessionId  Session identifier associated with the LLM call.
     *  @param usage      Normalised usage reported by the provider.
     */
    def record(traceId: String, sessionId: String, usage: LLMCallUsage): Unit =
    {
        val row = TokenUsage(
            id               = UUID.randomUUID().toString,
            traceId          = traceId,
            sessionId        = sessionId,
            model            = usage.model,
            promptTokens     = usage.promptTokens,
            completionTokens = usage.completionTokens,
            latencyMs        = usage.latencyMs,
            createdAt        = Instant.now().toString,
            kind             = usage.kind.value,
            tool             = usage.tool
        )
        runStore.insertTokenUsage(row)
        TraceLogger.info(
            traceId = traceId,
            msg     = "llm_call_complete",
            extra   = Map(
                "model"            -> usage.model,
                "kind"             -> usage.kind.value,
                "tool"             -> usage.tool,
                "detail"           -> usage.detail,
                "promptTokens"     -> usage.promptTokens.map(_.toString).getOrElse("unknown"),
                "completionTokens" -> usage.completionTokens.map(_.toString).getOrElse("unknown"),
                "latencyMs"        -> usage.latencyMs.toString,
                "sessionId"        -> sessionId
            )
        )
    }
}
