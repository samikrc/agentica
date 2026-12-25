package agentica.agent

import agentica.agent.AgentEvent
import agentica.audio.AudioRuntimeSettings
import agentica.setup.SetupCoordinator
import agentica.llm.{LLMProvider, LLMResponse, NativeToolCall, PreviousResponseNotFound}
import agentica.observability.{LLMCallUsage, OTelService, TokenAccounting, TraceLogger}
import io.opentelemetry.api.trace.{Span, SpanKind, StatusCode, Tracer}
import io.opentelemetry.context.Context
import agentica.permissions.{PermissionCoordinator, ScopeStore}
import agentica.search.{SearchIndex, SearchIndexDisabled}
import agentica.session.{AgentTurn, AgentTurnStep, AgentTurnStore, MemoryStore, Message, MessageRole, MessageStore, RunStatus, RunStore, Session, SessionStore, ToolRun}
import agentica.skills.SkillStore
import agentica.settings.{APIMode, AppSettings}
import agentica.shell.{SessionScratchpad, VirtualShell}
import agentica.tools.{DataServices, DocumentRuntimeSettings, ExecutionContext, ModelProviders, PermissionServices, ToolRuntimeSettings}
import agentica.tools.web.DomainTrust
import agentica.web.search.WebSearchConfig
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.concurrent.TrieMap
import scala.util.control.NonFatal

/**
 *  Full Phase 2 plan→act→observe agent loop.
 *  Iterates up to `settings.general.maxAgentLoopIterations` times, dispatching the native function
 *  calls (`tool_calls`) in each LLM response through [[VirtualShell]], injecting
 *  results as `tool`-role messages correlated by `tool_call_id`, until the model
 *  responds with no further tool calls.
 *  @param initialLLMProvider      Initial LLM provider for streaming; replaceable via [[updateProviders]].
 *  @param initialVLMProvider      Initial optional Vision LLM provider; replaceable via [[updateProviders]].
 *  @param messageStore             Persistence layer for chat messages.
 *  @param runStore                 Persistence layer for tool runs.
 *  @param agentTurnStore           Persistence layer for turn step trajectories.
 *  @param tokenAccounting          Records LLM token usage per call.
 *  @param virtualShell             Dispatches tool calls through the command registry.
 *  @param initialSettings          Application settings applied at construction (maxAgentLoopIterations, etc.);
 *                                  replaced for later runs by [[updateSettings]].
 *  @param scopeStore               Permission grant store for sensitive tools.
 *  @param memoryStore              Session-scoped key-value memory store.
 *  @param sessionStore             Persistence layer for session records; used to persist response IDs.
 *  @param searchIndex              Optional hybrid search index for workspace indexing.
 *  @param skillStore               Installed Agent Skills store.
 *  @param otelTracer               Optional OpenTelemetry tracer for dev-time span export.
 */
object AgentLoop
{
    /**
     *  User-role message appended to the single retry issued after an empty LLM
     *  response. The retry must differ from the failed call: at low temperature
     *  the model is near-deterministic and an identical input reproduces the same
     *  empty output, so the nudge both perturbs the input and tells the model
     *  explicitly that nothing visible arrived.
     */
    val EmptyResponseNudgeText: String =
        "Your previous response contained no visible output — no text and no tool calls " +
        "arrived, only internal reasoning at most. Respond now: if you need to call tools, " +
        "emit those tool calls; otherwise write your complete answer as visible text."
}

class AgentLoop(
    initialLLMProvider: LLMProvider,
    initialVLMProvider: Option[LLMProvider],
    messageStore:       MessageStore,
    runStore:           RunStore,
    agentTurnStore:     AgentTurnStore,
    tokenAccounting:    TokenAccounting,
    virtualShell:       VirtualShell,
    initialSettings:    AppSettings,
    scopeStore:         ScopeStore,
    memoryStore:        MemoryStore,
    sessionStore:       SessionStore,
    searchIndex:        SearchIndex = SearchIndexDisabled,
    skillStore:         SkillStore  = SkillStore.empty,
    otelTracer:         Tracer      = OTelService.tracer
) extends AgentEngine
{

    @volatile private var llmProvider: LLMProvider         = initialLLMProvider
    @volatile private var vlmProvider: Option[LLMProvider] = initialVLMProvider
    @volatile private var currentSettings: AppSettings     = initialSettings

    // Session-scoped visible evidence ledger. Keys are pairs extracted from the exact
    // rendered tool output shown to the model; the map survives across runs of a session
    // so a follow-up turn may cite evidence served by an earlier turn.
    private val citationLedgers = TrieMap.empty[String, TrieMap[CitationEvidence, Unit]]

    /** First-turn title generation service. */
    private val sessionTitleGenerator =
        new SessionTitleGenerator(() => llmProvider, tokenAccounting)

    /**
     *  Replaces the LLM and VLM providers used for all future runs.
     *  Thread-safe via `@volatile`; runs already in progress are unaffected.
     *  @param llm  New primary LLM provider.
     *  @param vlm  New optional VLM provider.
     */
    def updateProviders(llm: LLMProvider, vlm: Option[LLMProvider]): Unit =
    {
        llmProvider = llm
        vlmProvider = vlm
        val vlmName = vlm.map(_.modelName).getOrElse("(none; falling back to primary LLM)")
        println(s"[AgentLoop] Providers updated — LLM: ${llm.modelName}, VLM: $vlmName")
        TraceLogger.info("-", "providers_updated",
            Map("model" -> llm.modelName, "vlm" -> vlmName))
    }

    /**
     *  Replaces the settings used by future runs.
     *  Thread-safe via `@volatile`; runs already in progress keep the settings snapshot
     *  they started with, so a save cannot switch API mode between iterations of one run.
     *  @param settings  Settings to apply to subsequent runs.
     */
    def updateSettings(settings: AppSettings): Unit =
    {
        currentSettings = settings
        TraceLogger.info("-", "settings_updated",
            Map("apiMode"             -> settings.llm.apiMode.toString,
                "contextBudgetTokens" -> settings.general.contextBudgetTokens.toString,
                "maxAgentLoopIterations" -> settings.general.maxAgentLoopIterations.toString))
    }

    /**
     *  Discards in-memory state belonging to a deleted or restarted session.
     *  @param sessionId  Session identifier whose ephemeral evidence ledger should be dropped.
     */
    override def discardSessionState(sessionId: String): Unit =
    {
        citationLedgers.remove(sessionId)
    }

    /**
     *  Runs the full plan→act→observe loop for one user turn.
     *  Emits exactly one terminal event: [[AgentEvent.Final]], [[AgentEvent.Cancelled]],
     *  or [[AgentEvent.AgentError]].
     *  @param session     Active session metadata.
     *  @param history     Prior message history (assembled by caller).
     *  @param userMsg     New user message appended to the history.
     *  @param traceId     Trace ID for this run.
     *  @param cancelFlag       Polled between iterations and tool calls for external cancellation.
     *  @param permissionCoordinator  Coordinates one-shot UI permission requests for this run.
     *  @param emitToken        Called to emit each streamed text token from the LLM.
     *  @param emitEvent        Called to emit structured lifecycle SSE events.
     *  @param runId            Optional run identifier (defaults to `traceId` if omitted).
     */
    def run(
        session:         Session,
        history:         List[Message],
        userMsg:         Message,
        traceId:         String,
        cancelFlag:      AtomicBoolean,
        permissionCoordinator: PermissionCoordinator,
        emitToken:       String => Unit,
        emitEvent:       AgentEvent => Unit,
        runId:           String = ""
    ): Unit =
    {
        val vlmModel = vlmProvider.map(_.modelName).getOrElse("(none; falling back to primary LLM)")
        println(s"[AgentLoop] Using LLM model: ${llmProvider.modelName}")
        println(s"[AgentLoop] Using VLM model: $vlmModel")
        TraceLogger.info(traceId, "agent_loop_start",
            Map(
                "sessionId" -> session.id,
                "sessionModel" -> session.model,
                "llmModel" -> llmProvider.modelName,
                "vlmModel" -> vlmModel
            ))

        val effectiveRunId = if (runId.nonEmpty) runId else traceId
        val setupCoordinator = new SetupCoordinator(effectiveRunId)
        val runSpan = otelTracer.spanBuilder("agent_run")
            .setSpanKind(SpanKind.SERVER)
            .setAttribute("session_id", session.id)
            .setAttribute("run_id", effectiveRunId)
            .setAttribute("gen_ai.system", "agentica")
            .setAttribute("openinference.span.kind", "AGENT")
            .startSpan()

        try
        {
            runLoop(session, history, userMsg, traceId, cancelFlag, permissionCoordinator, setupCoordinator,
                emitToken, emitEvent, effectiveRunId, runSpan)
        }
        catch
        {
            case NonFatal(t) =>
                runSpan.recordException(t)
                runSpan.setStatus(StatusCode.ERROR, Option(t.getMessage).getOrElse(t.getClass.getName))
                throw t
        }
        finally
        {
            setupCoordinator.close()
            runSpan.end()
        }
    }

    /**
     *  Executes the plan→act→observe iteration loop (body of [[run]]), with span
     *  instrumentation for each iteration, LLM call, and tool dispatch.
     *  @param session     Active session metadata.
     *  @param history     Prior message history (assembled by caller).
     *  @param userMsg     New user message appended to the history.
     *  @param traceId     Trace ID for this run.
     *  @param cancelFlag       Polled between iterations and tool calls for external cancellation.
     *  @param permissionCoordinator  Coordinates one-shot UI permission requests for this run.
     *  @param setupCoordinator  Coordinates one-shot setup requests for this run.
     *  @param emitToken        Called to emit each streamed text token from the LLM.
     *  @param emitEvent        Called to emit structured lifecycle SSE events.
     *  @param effectiveRunId   Run identifier recorded on every span.
     *  @param runSpan          Root span for this run; iteration/LLM/tool spans parent under it.
     */
    private def runLoop(
        session:         Session,
        history:         List[Message],
        userMsg:         Message,
        traceId:         String,
        cancelFlag:      AtomicBoolean,
        permissionCoordinator: PermissionCoordinator,
        setupCoordinator: SetupCoordinator,
        emitToken:       String => Unit,
        emitEvent:       AgentEvent => Unit,
        effectiveRunId:  String,
        runSpan:         Span
    ): Unit =
    {
        // Snapshot so a settings save mid-run cannot change the API mode, budget, or
        // iteration cap between iterations of the same run.
        val settings = currentSettings

        // Accumulates assistant tool-call turns + tool-result messages added during the
        // current run. These are appended after the budget-windowed history on every
        // buildContext() call so the model always sees the full in-flight tool exchange.
        val toolResultTurns = scala.collection.mutable.ListBuffer.empty[Message]
        // Messages added by the most recent tool-dispatch iteration — the delta sent
        // to the Responses API on warm continuations.
        var lastTurnDelta: List[Message] = Nil
        // Accumulates ordered trajectory steps for AgentTurn persistence.
        val turnSteps       = scala.collection.mutable.ListBuffer.empty[AgentTurnStep]
        // Paginated document evidence newly exposed during this turn. Its presence is
        // what obligates the final answer to carry a provenance-valid citation.
        val currentTurnEvidence = scala.collection.mutable.Set.empty[CitationEvidence]

        /**
         *  Extracts visible document-page evidence from a completed file-tool result and
         *  records it both as newly served evidence for this turn and in the session-scoped
         *  ledger. Non-document tools are ignored even if their output happens to resemble
         *  a paginated read or search result.
         *  @param toolName        Canonical tool name that produced the result.
         *  @param renderedOutput  Final model-visible tool output after middleware and rendering.
         */
        def recordCitationEvidence(toolName: String, renderedOutput: String): Unit =
        {
            val evidence =
                if (toolName == "files_read" || toolName == "files_search" || toolName == "web_fetch")
                {
                    CitationVerification.evidenceInToolOutput(renderedOutput)
                }
                else Set.empty[CitationEvidence]
            if (evidence.nonEmpty)
            {
                currentTurnEvidence ++= evidence
                val ledger = citationLedgers.getOrElseUpdate(session.id, TrieMap.empty)
                evidence.foreach(entry => ledger.put(entry, ()))
            }
        }

        /**
         *  Computes the session-scoped evidence ledger available for validating the current
         *  final answer. In-memory evidence accumulated by this backend process is unioned
         *  with evidence reconstructed from persisted file-tool messages, covering sessions
         *  resumed after a backend restart.
         *  @return  Every visible `(file, page)` evidence pair known for this session.
         */
        def visibleSessionLedger(): Set[CitationEvidence] =
        {
            val memoryEvidence = citationLedgers.get(session.id).map(_.keys.toSet).getOrElse(Set.empty)
            val persistedEvidence = history
                .filter(message => message.role == MessageRole.Tool &&
                    (message.content.startsWith("$ files_read") ||
                        message.content.startsWith("$ files_search") ||
                        message.content.startsWith("$ web_fetch")))
                .flatMap(message => CitationVerification.evidenceInToolOutput(message.content))
                .toSet
            memoryEvidence ++ persistedEvidence
        }

        // Shared context for all tool calls within this run
        val sharedScratchpad = SessionScratchpad(Some(searchIndex), Some(session.id), Some(traceId))
        val sharedCtx = ExecutionContext(
            session         = session,
            traceId         = traceId,
            onEvent         = emitEvent,
            permissions     = PermissionServices(
                scopeStore  = scopeStore,
                coordinator = permissionCoordinator
            ),
            data            = DataServices(
                scratchpad  = sharedScratchpad,
                memoryStore = memoryStore,
                searchIndex = searchIndex,
                skills      = skillStore
            ),
            models          = ModelProviders(
                llm = llmProvider,
                vlm = vlmProvider
            ),
            tokenAccounting = Some(tokenAccounting),
            runtimeSettings = ToolRuntimeSettings(
                document = DocumentRuntimeSettings(
                    debugMode      = settings.general.debugMode,
                    vlmParallelism = settings.vlm.parallelism
                ),
                webSearch = WebSearchConfig.fromSettings(
                    selectedEngine = settings.web.searchProvider,
                    braveAPIKey    = settings.web.braveAPIKey,
                    tavilyAPIKey   = settings.web.tavilyAPIKey,
                    youAPIKey      = settings.web.youAPIKey,
                    serpAPIKey     = settings.web.serpAPIKey
                ),
                webFetch = agentica.tools.web.WebFetchConfig(
                    allowPDFTextFallback = settings.web.fetchPDFTextFallback,
                    trustedDomains = settings.web.trustedDomains
                        .flatMap(DomainTrust.normalizeEntry).toSet,
                    trustPopularDomains = settings.web.trustPopularDomains,
                    researchMode = session.researchMode != 0,
                    userNamedDomains = (history.filter(_.role == MessageRole.User).map(_.content) :+ userMsg.content)
                        .flatMap(DomainTrust.domainsInText).toSet
                ),
                audio = AudioRuntimeSettings.fromAppSettings(settings)
            ),
            setup = Some(setupCoordinator),
            cancelFlag = cancelFlag
        )
        var iteration = 1
        // Tracks the last Responses API response ID across all iterations in this run.
        // Loaded from the session at the start of the run; updated after every LLM call.
        var lastResponseId: Option[String] = session.lastResponseId

        // Rebuilds the full message list for the next LLM call on every iteration.
        // ContextManager applies the token-budget window to the persistent history,
        // then toolResultTurns (always included) are appended after.
        def buildContext(): List[Message] =
        {
            val assembled = ContextManager.assemble(
                history             = history,
                userMsg             = userMsg,
                session             = session,
                contextBudgetTokens = settings.general.contextBudgetTokens,
                traceId             = traceId
            )
            assembled ++ toolResultTurns.toList
        }

        // Some models intermittently return finishReason=stop with reasoning but
        // no content and no tool calls. Each episode is retried once with a nudge
        // appended to the input before surfacing empty_llm_response; a persistent
        // empty response still fails. The nudge is essential: at low temperature
        // the model is near-deterministic, so re-issuing the bit-identical call
        // almost always reproduces the same empty response (observed with qwen3.5
        // in evals). The allowance is per-episode — a model that hits this flake
        // once tends to hit it again later in the run — and resets whenever any
        // non-empty response arrives. The same transient continuation slot carries
        // citation-verification feedback; neither message is persisted to history.
        var emptyResponseRetried = false
        var continuationNudge: Option[Message] = None
        var citationRetries = 0

        var running = true
        while (running)
        {
            // --- Safety guards (checked before every LLM call) ---

            if (iteration > settings.general.maxAgentLoopIterations)
            {
                // Hard cap: prevents runaway loops on models that keep requesting tools.
                TraceLogger.warn(traceId, "max_iterations_exceeded",
                    Map("maxAgentLoopIterations" -> settings.general.maxAgentLoopIterations.toString))
                // Terminal path (runaway loop): drop this run's computed rows.
                purgeRunIndex(traceId)
                emitEvent(AgentEvent.AgentError("max_iterations_exceeded"))
                runSpan.setStatus(StatusCode.ERROR, "max_iterations_exceeded")
                running = false
            }
            else if (cancelFlag.get())
            {
                // The UI sent a cancel request (DELETE /runs/:runId sets this flag).
                TraceLogger.info(traceId, "agent_cancelled", Map("iteration" -> iteration.toString))
                // Terminal path (cancelled before the next LLM call): drop this run's computed rows.
                purgeRunIndex(traceId)
                emitEvent(AgentEvent.Cancelled)
                runSpan.setAttribute("status", "cancelled")
                running = false
            }
            else
            {
                // --- PLAN: signal iteration start, then call the LLM ---
                val iterSpan = otelTracer.spanBuilder(s"agent_iteration $iteration")
                    .setParent(runSpan.storeInContext(Context.root()))
                    .setSpanKind(SpanKind.INTERNAL)
                    .setAttribute("session_id", session.id)
                    .setAttribute("run_id", effectiveRunId)
                    .setAttribute("iteration", iteration.toLong)
                    .setAttribute("openinference.span.kind", "CHAIN")
                    .startSpan()
                emitEvent(AgentEvent.IterationBoundary(iteration))

                val buf = StringBuilder()
                // wrappedEmitToken captures each token into buf (for full-response parsing)
                // and simultaneously streams it to the SSE client via emitToken.
                val wrappedEmitToken = (tok: String) => { buf.append(tok); emitToken(tok) }

                val context = buildContext()
                // A pending synthetic continuation rides along on exactly one call:
                // appended at the end of the context, then cleared. It is never
                // persisted to history.
                val nudge = continuationNudge
                continuationNudge = None
                val callContext = nudge.fold(context)(n => context ++ List(n))
                emitEvent(AgentEvent.LLMCallStart(iteration, llmProvider.modelName, callContext.length))
                TraceLogger.info(traceId, "llm_call_start", Map(
                    "iteration" -> iteration.toString,
                    "model"     -> llmProvider.modelName,
                    "msgCount"  -> context.length.toString,
                    "context"   -> callContext.map(m =>
                        s"[${m.role.value}] ${m.content}"
                    ).mkString("\n---\n")
                ))

                // Select the input messages to send to the Responses API:
                //  - Cold start (no lastResponseId): send the full context so the server
                //    has the system prompt, history, and new user message.
                //  - Warm continuation, first iteration: the server already has all prior
                //    state — send only the new user message.
                //  - Warm continuation, subsequent iterations: the server retains the prior
                //    assistant function-call items — send only the correlated tool outputs.
                def llmInput: List[Message] = lastResponseId match
                {
                    case None    => callContext
                    case Some(_) =>
                        if (nudge.isDefined) nudge.toList
                        else if (iteration == 1) List(userMsg)
                        else lastTurnDelta.filter(_.role == MessageRole.Tool)
                }

                def callProvider(): LLMResponse = settings.llm.apiMode match
                {
                    case APIMode.Responses =>
                        llmProvider.streamResponses(llmInput, wrappedEmitToken, lastResponseId,
                            virtualShell.toolSchemas)
                    case APIMode.ChatCompletions =>
                        llmProvider.streamChatCompletions(callContext, wrappedEmitToken,
                            virtualShell.toolSchemas)
                }

                val llmSpan = otelTracer.spanBuilder(s"chat ${llmProvider.modelName}")
                    .setParent(iterSpan.storeInContext(Context.root()))
                    .setSpanKind(SpanKind.CLIENT)
                    .setAttribute("session_id", session.id)
                    .setAttribute("run_id", effectiveRunId)
                    .setAttribute("iteration", iteration.toLong)
                    .setAttribute("gen_ai.system", "agentica")
                    .setAttribute("gen_ai.request.model", llmProvider.modelName)
                    .setAttribute("gen_ai.operation.name", "chat")
                    .setAttribute("llm.model_name", llmProvider.modelName)
                    .setAttribute("openinference.span.kind", "LLM")
                    .startSpan()

                val llmResponseOpt: Option[LLMResponse] = try
                {
                    val response = try callProvider()
                    catch
                    {
                        case ex: PreviousResponseNotFound if lastResponseId.isDefined =>
                            // The server no longer holds the chain (restart, model unload,
                            // eviction). Drop the stale id in memory and in the session row,
                            // then retry once as a cold start so the session is not bricked.
                            TraceLogger.warn(traceId, "previous_response_not_found",
                                Map("iteration" -> iteration.toString, "error" -> ex.getMessage))
                            lastResponseId = None
                            sessionStore.clearLastResponseID(session.id)
                            callProvider()
                    }
                    Some(response)
                }
                catch
                {
                    case ex: Exception =>
                        llmSpan.recordException(ex)
                        llmSpan.setStatus(StatusCode.ERROR, ex.getMessage)
                        llmSpan.end()
                        TraceLogger.error(traceId, "llm_stream_error",
                            Map("iteration" -> iteration.toString, "error" -> ex.getMessage))
                        // Terminal path (provider failure): drop this run's computed rows.
                        purgeRunIndex(traceId)
                        emitEvent(AgentEvent.AgentError(ex.getMessage))
                        iterSpan.setStatus(StatusCode.ERROR, ex.getMessage)
                        iterSpan.end()
                        runSpan.setStatus(StatusCode.ERROR, ex.getMessage)
                        running = false
                        None
                }

                llmResponseOpt.foreach { llmResponse =>
                    llmSpan.setAttribute("gen_ai.usage.input_tokens", llmResponse.promptTokens.toLong)
                    llmSpan.setAttribute("gen_ai.usage.output_tokens", llmResponse.completionTokens.toLong)
                    llmSpan.setAttribute("gen_ai.usage.total_tokens", (llmResponse.promptTokens + llmResponse.completionTokens).toLong)
                    llmResponse.finishReason.foreach(fr => llmSpan.setAttribute("gen_ai.response.finish_reasons", fr))
                    llmSpan.setAttribute("llm.token_count.prompt", llmResponse.promptTokens.toLong)
                    llmSpan.setAttribute("llm.token_count.completion", llmResponse.completionTokens.toLong)
                    llmSpan.setAttribute("llm.token_count.total", (llmResponse.promptTokens + llmResponse.completionTokens).toLong)
                    llmSpan.end()

                    // Persist the new response ID so the next iteration (and next run) can use it.
                    llmResponse.responseId.foreach { rid =>
                        lastResponseId = Some(rid)
                        sessionStore.updateLastResponseID(session.id, rid)
                    }
                    tokenAccounting.record(traceId, session.id, LLMCallUsage.chat(llmResponse))

                    val responseText = buf.toString

                    TraceLogger.info(traceId, "llm_response", Map(
                        "iteration" -> iteration.toString,
                        "response"  -> responseText
                    ))

                    // --- ACT: read native tool calls from the structured response ---
                    // Deduplicate to guard against models repeating the same call.
                    val toolCalls = llmResponse.toolCalls
                        .distinctBy(c => (c.name, c.argumentsJson))

                    // A non-empty response proves the model is producing output
                    // again: re-arm the per-episode empty-response retry allowance.
                    if (toolCalls.nonEmpty || responseText.trim.nonEmpty)
                    {
                        emptyResponseRetried = false
                    }

                    if (toolCalls.nonEmpty)
                    {
                        TraceLogger.info(traceId, "tool_calls_received", Map(
                            "iteration" -> iteration.toString,
                            "count"     -> toolCalls.length.toString,
                            "calls"     -> toolCalls.map(c => s"${c.name}(${c.argumentsJson})").mkString(" | ")
                        ))
                    }

                    if (toolCalls.isEmpty && responseText.trim.isEmpty && !emptyResponseRetried)
                    {
                        emptyResponseRetried = true
                        continuationNudge = Some(Message(
                            id        = "",
                            sessionId = session.id,
                            role      = MessageRole.User,
                            content   = AgentLoop.EmptyResponseNudgeText,
                            timestamp = ""
                        ))
                        TraceLogger.warn(traceId, "empty_llm_response_retry", Map(
                            "iteration"        -> iteration.toString,
                            "finishReason"     -> llmResponse.finishReason.getOrElse("unknown"),
                            "reasoningChars"   -> llmResponse.reasoningContent.fold(0)(_.length).toString,
                            "completionTokens" -> llmResponse.completionTokens.toString,
                            "nudge"            -> "true"
                        ))
                        iterSpan.setAttribute("empty_response_retry", true)
                        iterSpan.end()
                        // Fall through to the next iteration, which re-issues the
                        // call with the nudge appended to the input.
                    }
                    else if (toolCalls.isEmpty && responseText.trim.isEmpty)
                    {
                        val diagnostic =
                            s"empty_llm_response finishReason=${llmResponse.finishReason.getOrElse("unknown")} " +
                            s"reasoningChars=${llmResponse.reasoningContent.fold(0)(_.length)} " +
                            s"completionTokens=${llmResponse.completionTokens}"
                        TraceLogger.error(traceId, "empty_llm_response", Map(
                            "iteration"        -> iteration.toString,
                            "finishReason"     -> llmResponse.finishReason.getOrElse("unknown"),
                            "reasoningChars"   -> llmResponse.reasoningContent.fold(0)(_.length).toString,
                            "completionTokens" -> llmResponse.completionTokens.toString
                        ))
                        // Terminal path (empty/unusable model response): drop this run's computed rows.
                        purgeRunIndex(traceId)
                        emitEvent(AgentEvent.AgentError(diagnostic))
                        iterSpan.setStatus(StatusCode.ERROR, diagnostic)
                        iterSpan.end()
                        runSpan.setStatus(StatusCode.ERROR, diagnostic)
                        running = false
                    }
                    else if (toolCalls.isEmpty)
                    {
                        // No tool calls and non-empty content → the model is done,
                        // unless paginated evidence served this turn requires citation
                        // verification first.
                        val finalText = CitationVerification.stripRetryPreamble(responseText)
                        val sessionLedger = visibleSessionLedger()
                        val citationValid = CitationVerification.hasValidCitation(finalText, sessionLedger)
                        val citationObligated = currentTurnEvidence.nonEmpty

                        // Gate only turns that received new paginated evidence. Evidence from
                        // earlier turns may satisfy the citation, but does not by itself obligate
                        // this turn; the retry budget applies to the whole user turn rather than
                        // resetting after every intermediate tool call.
                        if (citationObligated && !citationValid && citationRetries < CitationVerification.MaxRetries)
                        {
                            citationRetries += 1
                            // Keep the rejected draft in the transient in-flight context
                            // (not persistent history), then send deterministic feedback.
                            toolResultTurns.append(Message(
                                id        = "",
                                sessionId = session.id,
                                role      = MessageRole.Assistant,
                                content   = finalText,
                                timestamp = ""
                            ))
                            // The feedback is deliberately user-shaped: providers do not have a
                            // verifier role, and this is the least surprising way to continue the
                            // same conversation. It lives only in `continuationNudge`, so it is
                            // sent once and never persisted as user history.
                            continuationNudge = Some(Message(
                                id        = "",
                                sessionId = session.id,
                                role      = MessageRole.User,
                                content   = CitationVerification.feedbackFor(finalText, sessionLedger),
                                timestamp = ""
                            ))
                            TraceLogger.warn(traceId, "citation_verification_retry", Map(
                                "iteration" -> iteration.toString,
                                "retry"     -> citationRetries.toString,
                                "ledgerSize" -> sessionLedger.size.toString
                            ))
                            iterSpan.setAttribute("citation_verification_retry", true)
                            iterSpan.end()
                            // Do not persist or emit Final for this draft. Leaving `running`
                            // true makes the next loop iteration issue exactly one continuation
                            // call carrying the transient assistant draft plus feedback.
                        }
                        else
                        {
                            // Reaching this branch means either the citation is valid, the turn
                            // was never obligated, or the retry budget is exhausted. Only the last
                            // case is `uncited`; fail-open is deliberate so verification cannot
                            // deadlock completion of an otherwise usable answer.
                            val uncited = citationObligated && !citationValid
                            if (uncited)
                            {
                                TraceLogger.warn(traceId, "citation_verification_uncited", Map(
                                    "iteration" -> iteration.toString,
                                    "retries"   -> citationRetries.toString,
                                    "ledgerSize" -> sessionLedger.size.toString
                                ))
                                iterSpan.setAttribute("citation_uncited", true)
                            }
                            // Persistence is the commit point of the gate: the exact text stored
                            // here is the text exposed as the turn's final answer, and the
                            // metadata travels with the turn for later eval measurement.
                            val assistantMsg = messageStore.append(session.id, MessageRole.Assistant, finalText)
                            agentTurnStore.insert(AgentTurn(
                                id             = java.util.UUID.randomUUID().toString,
                                sessionId      = session.id,
                                userMsgId      = userMsg.id,
                                assistantMsgId = assistantMsg.id,
                                steps          = turnSteps.toList,
                                traceId        = traceId,
                                timestamp      = Instant.now().toString,
                                metadata       = if (uncited) Map("uncited" -> "true") else Map.empty
                            ))
                            TraceLogger.info(traceId, "agent_loop_complete", Map(
                                "sessionId"        -> session.id,
                                "assistantMsgId"   -> assistantMsg.id,
                                "iterations"       -> iteration.toString,
                                "promptTokens"     -> llmResponse.promptTokens.toString,
                                "completionTokens" -> llmResponse.completionTokens.toString
                            ))
                            val generatedTitle = if (history.isEmpty && sessionTitleGenerator.canReplace(session.title))
                            {
                                Some(sessionTitleGenerator.generate(userMsg.content, finalText, session.id, traceId))
                            }
                            else
                            {
                                None
                            }
                            emitEvent(AgentEvent.Final(assistantMsg.id, generatedTitle))
                            // Terminal path (successful final answer): drop this run's computed rows.
                            purgeRunIndex(traceId)
                            iterSpan.end()
                            runSpan.setAttribute("status", "ok")
                            runSpan.setAttribute("assistant_message_id", assistantMsg.id)
                            runSpan.setAttribute("iterations", iteration.toLong)
                            running = false
                        }
                    }
                    else
                    {
                        // --- OBSERVE: dispatch each native tool call and emit tool results ---

                        // The assistant turn carries the model's verbatim tool_calls payload so
                        // providers can correlate each role=tool result with its tool_call_id.
                        val assistantTurnMsg = messageStore.appendMessage(Message(
                            id            = "",
                            sessionId     = session.id,
                            role          = MessageRole.Assistant,
                            content       = responseText,
                            timestamp     = "",
                            toolCallsJson = Some(nativeCallsJSON(toolCalls))
                        ))
                        toolResultTurns.append(assistantTurnMsg)

                        val newTurns = scala.collection.mutable.ListBuffer(assistantTurnMsg)

                        var cancelled = false
                        val callIter  = toolCalls.iterator
                        while (callIter.hasNext && !cancelled)
                        {
                            val tc = callIter.next()
                            if (cancelFlag.get())
                            {
                                // Check for cancellation between individual tool dispatches.
                                TraceLogger.info(traceId, "agent_cancelled_in_tool",
                                    Map("iteration" -> iteration.toString))
                                // Terminal path (cancelled between tool dispatches): drop this run's computed rows.
                                purgeRunIndex(traceId)
                                emitEvent(AgentEvent.Cancelled)
                                iterSpan.setAttribute("status", "cancelled")
                                iterSpan.end()
                                runSpan.setAttribute("status", "cancelled")
                                cancelled = true
                                running   = false
                            }
                            else
                            {
                                val toolSpan = otelTracer.spanBuilder(s"tool ${tc.name}")
                                    .setParent(iterSpan.storeInContext(Context.root()))
                                    .setSpanKind(SpanKind.INTERNAL)
                                    .setAttribute("session_id", session.id)
                                    .setAttribute("run_id", effectiveRunId)
                                    .setAttribute("iteration", iteration.toLong)
                                    .setAttribute("gen_ai.operation.name", "tool")
                                    .setAttribute("gen_ai.tool.name", tc.name)
                                    .setAttribute("tool.name", tc.name)
                                    .setAttribute("tool.args_hash", OTelService.hashArgs(tc.argumentsJson))
                                    .setAttribute("openinference.span.kind", "TOOL")
                                    .startSpan()
                                val nativeDisplay = virtualShell.describeNative(tc.name, tc.argumentsJson)
                                emitEvent(AgentEvent.ToolCallStart(nativeDisplay, ""))
                                val t0 = System.currentTimeMillis()
                                // Dispatch: function name + JSON args → Command → registry → Presentation.
                                // Malformed names/args come back as an error AgentResponse so the
                                // model can observe and self-correct (never silently dropped).
                                val (displayCmd, response) = virtualShell.executeNative(
                                    tc.name, tc.argumentsJson, sharedCtx)
                                val durMs = System.currentTimeMillis() - t0
                                recordCitationEvidence(tc.name, response.text)
                                val isErr = response.text.contains("\nerror:")
                                toolSpan.setAttribute("tool.duration_ms", durMs)
                                toolSpan.setAttribute("tool.status", if (isErr) "error" else "success")
                                if (isErr) toolSpan.setStatus(StatusCode.ERROR, "tool_execution_error")
                                toolSpan.end()
                                emitEvent(AgentEvent.ToolCallResult(displayCmd, response.text, durMs))

                                val toolMsg = messageStore.appendMessage(Message(
                                    id         = "",
                                    sessionId  = session.id,
                                    role       = MessageRole.Tool,
                                    content    = response.text,
                                    timestamp  = "",
                                    toolCallId = Some(tc.id)
                                ))
                                toolResultTurns.append(toolMsg)
                                newTurns.append(toolMsg)

                                // Persist the tool run immediately (per-call, not end-of-run)
                                // so partial runs survive cancellation or JVM crash.
                                val toolName = tc.name
                                runStore.insertRun(ToolRun(
                                    id         = UUID.randomUUID().toString,
                                    sessionId  = session.id,
                                    tool       = toolName,
                                    input      = displayCmd,
                                    output     = response.text,
                                    status     = if (isErr) RunStatus.Error else RunStatus.Success,
                                    traceId    = traceId,
                                    durationMs = durMs,
                                    iteration  = iteration
                                ))
                                turnSteps.append(AgentTurnStep(
                                    stepType   = agentica.session.StepType.ToolCall,
                                    iteration  = iteration,
                                    content    = "",
                                    command    = displayCmd,
                                    result     = response.text,
                                    durationMs = durMs
                                ))
                                TraceLogger.info(traceId, agentica.session.StepType.ToolCall.value, Map(
                                    "iteration"  -> iteration.toString,
                                    "command"    -> displayCmd,
                                    "durationMs" -> durMs.toString
                                ))
                            }
                        }

                        if (!cancelled)
                        {
                            // Record the thinking step for this iteration before injecting tool results.
                            turnSteps.append(AgentTurnStep(
                                stepType   = agentica.session.StepType.Thinking,
                                iteration  = iteration,
                                content    = responseText,
                                command    = "",
                                result     = "",
                                durationMs = 0L
                            ))
                            lastTurnDelta = newTurns.toList
                            iterSpan.end()
                            iteration += 1
                            // Loop back to PLAN: the model will read the tool results and decide next action.
                        }
                    }
                }
            }
        }
    }

    /**
     *  Drops the chunk-index rows produced by this run's computed scratch entries.
     *
     *  `SessionScratchpad` computed keys (`__result_N__`) restart their counter every
     *  run, and stored rows are run-qualified, so rows left behind by a finished run
     *  can never be read again — they would only accumulate. Every terminal path
     *  (final answer, cancellation, max iterations, provider failure) therefore purges
     *  them; file-backed stored rows are session-scoped and deliberately kept.
     *
     *  @param traceId  Trace identifier doubling as the run id for index rows.
     */
    private def purgeRunIndex(traceId: String): Unit = searchIndex.deleteRun(traceId)

    /**
     *  Serialises native tool calls into the OpenAI `tool_calls` wire shape, stored on
     *  the assistant message so it can be echoed verbatim to providers on resend.
     *  @param calls  Tool calls requested by the model in one response.
     *  @return       JSON array string in the provider's `tool_calls` shape.
     */
    private def nativeCallsJSON(calls: List[NativeToolCall]): String =
    {
        val arr: ujson.Arr = ujson.Arr.from(calls.map { c =>
            ujson.Obj(
                "id"       -> c.id,
                "type"     -> "function",
                "function" -> ujson.Obj("name" -> c.name, "arguments" -> c.argumentsJson)
            )
        })
        ujson.write(arr)
    }
}
