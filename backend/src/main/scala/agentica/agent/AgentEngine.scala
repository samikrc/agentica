package agentica.agent

import agentica.setup.SetupProgress
import agentica.llm.LLMProvider
import agentica.permissions.{PermissionCoordinator, PermissionPromptTarget}
import agentica.session.{Session, Message}
import agentica.settings.AppSettings
import java.util.concurrent.atomic.AtomicBoolean

/**
 *  Pluggable agent engine interface.
 *  Phase 1: one implementation (AgentLoop stub — single LLM call, no tool dispatch).
 *  Phase 2+: full plan→act→observe loop with virtual shell dispatch.
 */
trait AgentEngine
{

    /**
     *  Runs the agent for one user turn.
     *  @param session     Current session (contains model, rootPath, etc.).
     *  @param history     Full message history for this session (for context assembly).
     *  @param userMsg     The new user message just appended.
     *  @param traceId     Trace ID for this turn (propagated to logger + token accounting).
     *  @param cancelFlag       Polled between iterations and tool calls; set externally to cancel the run.
     *  @param permissionCoordinator  Coordinates one-shot UI permission requests for this run.
     *  @param emitToken        Called to emit each streamed text token from the LLM.
     *  @param emitEvent        Called to emit structured lifecycle SSE events.
     *  @param runId            Optional run identifier (defaults to `traceId` if omitted).
     */
    def run(
        session:          Session,
        history:          List[Message],
        userMsg:          Message,
        traceId:          String,
        cancelFlag:       AtomicBoolean,
        permissionCoordinator: PermissionCoordinator,
        emitToken:        String => Unit,
        emitEvent:        AgentEvent => Unit,
        runId:            String = ""
    ): Unit

    /**
     *  Replaces the LLM and VLM provider instances used for future runs.
     *  Called when the user saves updated settings (e.g. a new model name or server URL)
     *  so the change takes effect without a server restart.
     *  Runs in-progress are not affected — they retain the provider snapshot they started with.
     *  @param llm  New primary LLM provider.
     *  @param vlm  New optional VLM provider (`None` if VLM is not configured).
     */
    def updateProviders(llm: LLMProvider, vlm: Option[LLMProvider]): Unit

    /**
     *  Replaces the settings used by future runs.
     *  Called when the user saves settings so non-provider changes (`apiMode`,
     *  `contextBudgetTokens`, `maxAgentLoopIterations`, `debugMode`, `vlmParallelism`) take
     *  effect without a server restart. Runs already in progress keep the settings
     *  snapshot they started with.
     *  @param settings  Settings to apply to subsequent runs.
     */
    def updateSettings(settings: AppSettings): Unit

    /**
     *  Discards ephemeral in-memory state associated with a deleted or restarted session.
     *  Implementations with no session-keyed state may use the default no-op.
     *  @param sessionId  Deleted or restarted session identifier.
     */
    def discardSessionState(sessionId: String): Unit = ()
}

/**
 *  Structured lifecycle events emitted by [[AgentEngine]] implementations
 *  during a single agent turn, propagated to the SSE stream via [[Routes]].
 */
enum AgentEvent
{
    /**
     *  Marks the start of a new plan-act-observe iteration.
     *  @param iteration  1-based iteration counter.
     */
    case IterationBoundary(iteration: Int)

    /**
     *  Emitted immediately before the LLM call on each iteration.
     *  @param iteration   1-based iteration counter.
     *  @param model       Model name being called.
     *  @param msgCount    Number of messages in the assembled context.
     */
    case LLMCallStart(iteration: Int, model: String, msgCount: Int)

    /**
     *  Signals that the agent is about to invoke a tool.
     *  @param tool   Full tool name (e.g. `"files_read"`).
     *  @param input  JSON-serialised input arguments.
     */
    case ToolCallStart(tool: String, input: String)

    /**
     *  Carries the result of a completed tool invocation.
     *  @param tool        Full tool name.
     *  @param output      JSON-serialised tool output.
     *  @param durationMs  Wall-clock duration of the tool call in milliseconds.
     */
    case ToolCallResult(tool: String, output: String, durationMs: Long)

    /**
     *  Signals successful completion of the turn; carries the persisted message ID.
     *  @param assistantMessageId  UUID of the assistant [[Message]] written to the DB.
     *  @param sessionTitle        Optional generated session title for the first completed turn.
     */
    case Final(assistantMessageId: String, sessionTitle: Option[String])

    /**
     *  Signals that the turn was cancelled by the user before completion.
     */
    case Cancelled

    /**
     *  Signals an unrecoverable error during the turn.
     *  @param message  Human-readable error description.
     */
    case AgentError(message: String)

    /**
     *  Signals that a sensitive tool requires user permission before proceeding.
     *  The agent run is suspended until the UI modal posts a decision.
     *  @param requestId Unique identifier for this permission prompt within the run.
     *  @param tool      Canonical tool name, e.g. `"files_write"`.
     *  @param path      Compact target label or combined target labels shown by legacy clients.
     *  @param options   Human-readable TTL option labels presented to the user.
     *  @param targets   UI-facing descriptions of every missing target.
     */
    case PermissionRequired(
        requestId: String,
        tool:      String,
        path:      Option[String],
        options:   List[String],
        targets:   List[PermissionPromptTarget]
    )

    /**
     *  Emitted by long-running tools to report incremental progress.
     *  @param tool     Canonical tool name, e.g. `"files_read_pdf"`.
     *  @param message  Human-readable progress description, e.g. `"Transcribing page 3 / 12"`.
     *  @param current  Current step (1-based).
     *  @param total    Total number of steps.
     */
    case ToolProgress(tool: String, message: String, current: Int, total: Int)

    /**
     *  Emitted when a tool needs user approval for a setup flow.
     *  @param requestId  Setup request identifier.
     *  @param kind       Setup flow identifier, e.g. `audio-transcription`.
     *  @param tool       Tool requesting setup.
     *  @param planJson   Serialized setup plan payload.
     */
    case SetupRequired(requestId: String, kind: String, tool: String, planJson: String)

    /**
     *  Emitted while an approved setup download is in progress.
     *  @param progress  Per-item download progress update.
     */
    case SetupProgressEvent(progress: SetupProgress)

    /**
     *  Emitted when a setup download batch finishes or fails.
     *  @param requestId  Setup request identifier.
     *  @param kind       Setup flow identifier.
     *  @param success    Whether all automatic downloads completed.
     *  @param message    Status or error summary.
     */
    case SetupComplete(requestId: String, kind: String, success: Boolean, message: String)
}
