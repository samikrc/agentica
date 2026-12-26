package agentica.observability

import agentica.llm.{LLMResponse, VisionResult}

/**
 *  Kinds of billable LLM call recorded in `token_usage`.
 *
 *  @param value  Persisted form written to the `kind` column.
 */
enum LLMCallKind(val value: String)
{
    /** Chat Completions or Responses API call made by the agent loop or title generator. */
    case Chat extends LLMCallKind("chat")

    /** Vision transcription call made by a document tool. */
    case Vision extends LLMCallKind("vision")
}

/**
 *  Companion for parsing persisted [[LLMCallKind]] values.
 */
object LLMCallKind
{
    /**
     *  Parses a persisted kind value.
     *  @param value  Stored `kind` column value.
     *  @return       Matching kind, or `None` when the value is unknown.
     */
    def fromValue(value: String): Option[LLMCallKind] =
        LLMCallKind.values.find(_.value == value)
}

/**
 *  One billable LLM call, normalised across call shapes.
 *
 *  Every caller — the agent loop, the title generator, and any tool that spends LLM
 *  tokens — records through a single [[TokenAccounting.record]] entry point by building
 *  one of these. A new call shape therefore needs a constructor here rather than a new
 *  accounting method.
 *
 *  @param model             Model name used for the call.
 *  @param kind              What produced the call ([[LLMCallKind]]).
 *  @param promptTokens      Prompt tokens consumed, or `None` when the provider reported none.
 *  @param completionTokens  Completion tokens produced, or `None` when the provider reported none.
 *  @param latencyMs         End-to-end call latency in milliseconds.
 *  @param tool              Tool that made the call, e.g. `"files_read_pdf_to_markdown"`;
 *                           empty for agent-loop and title calls.
 *  @param detail            Free-form attribution for logs, e.g. `"page 3"`.
 */
case class LLMCallUsage(
    model:            String,
    kind:             LLMCallKind,
    promptTokens:     Option[Int],
    completionTokens: Option[Int],
    latencyMs:        Long,
    tool:             String = "",
    detail:           String = ""
)

/**
 *  Constructors adapting provider results into [[LLMCallUsage]].
 */
object LLMCallUsage
{
    /**
     *  Adapts a chat-completions or Responses API result.
     *
     *  Chat usage counts are non-optional in [[LLMResponse]], so they are always recorded
     *  as reported counts (a provider that omits its usage block reports zeros there).
     *
     *  @param response  Provider response carrying usage and latency.
     *  @return          Normalised usage for [[TokenAccounting.record]].
     */
    def chat(response: LLMResponse): LLMCallUsage =
        LLMCallUsage(
            model            = response.model,
            kind             = LLMCallKind.Chat,
            promptTokens     = Some(response.promptTokens),
            completionTokens = Some(response.completionTokens),
            latencyMs        = response.latencyMs
        )

    /**
     *  Adapts one vision transcription result from a document tool.
     *
     *  @param tool        Tool that made the call, e.g. `"files_read_pdf_to_markdown"`.
     *  @param model       Vision model name used for the call.
     *  @param pageNumber  1-based page or slide number that was transcribed.
     *  @param result      Provider-reported usage and latency for the page.
     *  @return            Normalised usage for [[TokenAccounting.record]].
     */
    def vision(tool: String, model: String, pageNumber: Int, result: VisionResult): LLMCallUsage =
        visionDetail(tool, model, s"page $pageNumber", result)

    /**
     *  Adapts one vision-model result with a caller-supplied attribution detail.
     *  Used for non-page-shaped calls such as image-type classification while
     *  preserving the same persisted `vision` kind and tool attribution.
     *
     *  @param tool    Tool that made the call, e.g. `"files_read_image_to_markdown"`.
     *  @param model   Vision model name used for the call.
     *  @param detail  Free-form attribution for logs, e.g. `"classifier"`.
     *  @param result  Provider-reported usage and latency for the call.
     *  @return        Normalised usage for [[TokenAccounting.record]].
     */
    def visionDetail(tool: String, model: String, detail: String, result: VisionResult): LLMCallUsage =
        LLMCallUsage(
            model            = model,
            kind             = LLMCallKind.Vision,
            promptTokens     = result.promptTokens,
            completionTokens = result.completionTokens,
            latencyMs        = result.latencyMs,
            tool             = tool,
            detail           = detail
        )
}
