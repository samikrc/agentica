package agentica.tools

import agentica.agent.AgentEvent
import agentica.audio.AudioRuntimeSettings
import agentica.setup.SetupCoordinator
import java.util.concurrent.atomic.AtomicBoolean
import agentica.llm.LLMProvider
import agentica.permissions.{PermissionCoordinator, PermissionTargetKind, ScopeStore}
import agentica.session.{MemoryStore, Session}
import agentica.shell.SessionScratchpad
import scala.collection.immutable.ListMap

// ─── Argument schema ──────────────────────────────────────────────────────────

/**
 *  Descriptor for a single argument accepted by a tool.
 *  @param name         Argument name as it appears in the DSL, e.g. `"path"`.
 *  @param description  Human-readable description shown in help output.
 *  @param required     Whether the argument must be present for the tool to execute.
 *  @param default      Optional default value shown in help text.
 */
case class ArgSpec(
    name:        String,
    description: String,
    required:    Boolean,
    default:     Option[String] = None
)

/**
 *  Full schema for a single tool verb, used by [[agentica.shell.CommandRegistry]]
 *  to generate help text and system-prompt tool index.
 *  @param fullName    Canonical `family_verb` name, e.g. `"files_read"`.
 *  @param summary     One-line description for the help index.
 *  @param args        Ordered list of accepted argument specifications.
 *  @param example     An example invocation string shown in detailed help.
 */
case class CommandSchema(
    fullName: String,
    summary:  String,
    args:     List[ArgSpec],
    example:  String
)

// ─── Execution result types ───────────────────────────────────────────────────

/**
 *  Outcome of a tool execution's validation stage.
 *  @param message         Human-readable description of what was wrong.
 *  @param arg               Name of the offending argument, if applicable.
 *  @param hints             Optional hints surfaced to the model after the error.
 *  @param trySuggestions    Optional native tool-call suggestions the model can try instead.
 */
case class ArgError(
    message:         String,
    arg:             Option[String] = None,
    hints:           List[String]   = Nil,
    trySuggestions:  List[String]   = Nil
)

/**
 *  Closed set of tool execution status codes.
 */
enum ToolStatus
{
    /**
     *  The tool executed successfully.
     */
    case Ok

    /**
     *  The tool failed with a structured error.
     *  @param code            Machine-readable [[ErrorCode]]: `not_found`, `permission_denied`,
     *                         `invalid_args`, `path_escaped`, `internal_error`.
     *  @param message         Human-readable error description.
     *  @param hints           Contextual hints to surface in the presentation layer.
     *  @param trySuggestions  Suggested native tool invocations the agent can try.
     */
    case Err(
        code:            ErrorCode,
        message:         String,
        hints:           List[String] = Nil,
        trySuggestions:  List[String] = Nil
    )
}

/**
 *  Body of a tool result — either text content or a scratchpad reference.
 */
enum ToolBody
{
    /** Inline text body small enough to fit in the context window. */
    case Inline(text: String)
    /** Full content was stored in the scratchpad; ref is `$scratch/<path>`. */
    case ScratchRef(ref: String, sourcePath: String, sizeBytes: Long, lineCount: Int)
}

/**
 *  Typed output of the execution layer, before presentation rendering.
 *  @param status    Execution outcome.
 *  @param metadata  Key-value pairs surfaced as `─ key: value` metadata lines.
 *  @param body      Optional content body.
 */
case class ToolResult(
    status:   ToolStatus,
    // ListMap preserves insertion order so Presentation renders metadata lines predictably.
    metadata: ListMap[String, String] = ListMap.empty,
    body:     Option[ToolBody]    = None
)

/**
 *  Presentation-layer output: plain text ready for the LLM context window.
 *  @param text       Formatted text in the `AgentResponse` envelope format.
 *  @param durationMs Wall-clock time from dispatch to render completion.
 */
case class AgentResponse(text: String, durationMs: Long)

// ─── Permission target ────────────────────────────────────────────────────────

/**
 *  The protected resource a tool call needs a permission grant for.
 *  Declared by [[Tool.permissionTargets]] and enforced by
 *  [[agentica.permissions.PermissionMiddleware]] before dispatch.
 *  @param grantKey       Key checked and recorded in [[agentica.permissions.ScopeStore]]
 *                        — e.g. an absolute file path or directory prefix the grant covers.
 *  @param displayPath    Path shown to the user in the permission prompt.
 *  @param defaultPrefix  Prefix recorded when the client does not supply one, so
 *                        non-filesystem grants stay scoped to the approved target.
 *  @param kind           UI-facing category used to choose copy, defaults, and warning treatment.
 *  @param fullURL        Complete URL available behind the modal's expandable disclosure.
 *  @param reason         Short warning reason that does not include the suspicious value.
 */
case class PermissionTarget(
    grantKey:      String,
    displayPath:   Option[String],
    defaultPrefix: Option[String]          = None,
    kind:          PermissionTargetKind    = PermissionTargetKind.Generic,
    fullURL:       Option[String]          = None,
    reason:        Option[String]          = None
)

// ─── Execution context ────────────────────────────────────────────────────────

/**
 *  Permission collaborators used by middleware and sensitive tools.
 *  @param scopeStore   Permission grant store checked before dispatch and consumed after successful use.
 *  @param coordinator  Coordinates one-shot permission prompts with the UI.
 */
case class PermissionServices(
    scopeStore:  ScopeStore,
    coordinator: PermissionCoordinator
)

/**
 *  Local persistence and retrieval services available to tools.
 *  @param scratchpad   Session-scoped large-output cache.
 *  @param memoryStore  Session-scoped key-value memory store.
 *  @param searchIndex  FTS5 chunk index backing ranked retrieval; defaults to a disabled no-op.
 *  @param skills       Installed Agent Skills store; defaults to an empty store.
 */
case class DataServices(
    scratchpad:  SessionScratchpad,
    memoryStore: MemoryStore,
    searchIndex: agentica.search.SearchIndex = agentica.search.SearchIndexDisabled,
    skills:      agentica.skills.SkillStore = agentica.skills.SkillStore.empty
)

/**
 *  Constructed model providers available to tools.
 *  @param llm  Primary LLM provider for chat completions.
 *  @param vlm  Optional Vision LLM provider for document ingestion; callers fall back to `llm` when absent.
 */
case class ModelProviders(
    llm: LLMProvider,
    vlm: Option[LLMProvider]
)

/**
 *  Runtime settings for document ingestion and vision transcription.
 *  @param debugMode       When true, page images sent to the VLM are saved to a debug directory.
 *  @param vlmParallelism  Number of concurrent VLM calls per batch when transcribing document pages.
 */
case class DocumentRuntimeSettings(
    debugMode:      Boolean = false,
    vlmParallelism: Int     = 1
)

/**
 *  Immutable tool-facing settings snapshot for one agent run.
 *  New feature configuration should be added as a cohesive section here rather
 *  than as another top-level [[ExecutionContext]] parameter.
 *  @param document   Document-ingestion and vision-transcription settings.
 *  @param webSearch  Web-search settings snapshot.
 *  @param webFetch   Web-fetch settings snapshot.
 *  @param audio      Audio-transcription settings snapshot.
 */
case class ToolRuntimeSettings(
    document:  DocumentRuntimeSettings = DocumentRuntimeSettings(),
    webSearch: agentica.web.search.WebSearchConfig = agentica.web.search.WebSearchConfig(),
    webFetch:  agentica.tools.web.WebFetchConfig = agentica.tools.web.WebFetchConfig(),
    audio:     AudioRuntimeSettings = AudioRuntimeSettings()
)

/**
 *  Runtime context threaded through every tool call within a single agent run.
 *  @param session          The active session (carries `rootPath`, `id`, etc.).
 *  @param traceId          Trace identifier for this agent run, used in all log lines.
 *  @param onEvent          Callback to emit structured [[AgentEvent]] SSE events from within a tool.
 *  @param permissions      Permission grant store and run-scoped prompt coordinator.
 *  @param data             Local scratchpad, memory, and indexed-retrieval services.
 *  @param models           Constructed primary and vision model providers.
 *  @param tokenAccounting  Optional accounting sink for VLM transcription calls; `None` in tests
 *                          and harnesses that do not persist usage.
 *  @param runtimeSettings  Immutable tool-facing settings snapshot for the current run.
 *  @param setup            Per-run generic setup approval coordinator, when available.
 *  @param cancelFlag       Run cancellation flag, when available.
 */
case class ExecutionContext(
    session:          Session,
    traceId:          String,
    onEvent:          AgentEvent => Unit,
    permissions:      PermissionServices,
    data:             DataServices,
    models:           ModelProviders,
    tokenAccounting:  Option[agentica.observability.TokenAccounting] = None,
    runtimeSettings:  ToolRuntimeSettings = ToolRuntimeSettings(),
    setup:            Option[SetupCoordinator] = None,
    cancelFlag:       AtomicBoolean = new AtomicBoolean(false)
)

// ─── Tool trait ───────────────────────────────────────────────────────────────

/**
 *  Contract for all Agentica tool implementations.
 *
 *  The three-stage pipeline — `validate → execute → render` — is the sole
 *  contract between [[agentica.shell.VirtualShell]] and a tool implementation.
 *  Each stage is independently testable.
 *
 *  @tparam I  Validated input type produced by `validate`.
 *  @tparam O  Raw output type produced by `execute`.
 */
trait Tool[I, O]
{
    /**
     *  Canonical `family_verb` name, e.g. `"files_read"`.
     *  Must match the key used when registering with [[agentica.shell.CommandRegistry]].
     *  @return  Canonical tool identifier.
     */
    def name: String

    /**
     *  Full argument schema; used by [[agentica.shell.CommandRegistry]] for help and system prompt generation.
     *  @return  Tool argument schema.
     */
    def schema: CommandSchema

    /**
     *  Validates raw argument strings from the parsed [[agentica.shell.Command]].
     *  Returns a typed input value or a structured error without touching the filesystem.
     *  @param args  Raw key-value argument map from the tokenizer.
     *  @return      Validated typed input or a structured argument error.
     */
    def validate(args: Map[String, String]): Either[ArgError, I]

    /**
     *  Declares the resource needing a permission grant for this call.
     *
     *  Consulted by [[agentica.permissions.PermissionMiddleware]] before dispatch;
     *  sensitive tools override it. Must mirror `execute`'s preconditions: return
     *  `None` when no permission applies — including when the call will fail or
     *  short-circuit before reaching the protected operation, so the user is
     *  never prompted for work that cannot proceed.
     *
     *  @param input  Validated input produced by `validate`.
     *  @param ctx    Runtime execution context.
     *  @return       The [[PermissionTarget]] needing a grant, or `None` when the
     *                call does not reach a protected operation.
     */
    def permissionTarget(input: I, ctx: ExecutionContext): Option[PermissionTarget] = None

    /**
     *  Declares every protected resource needing a grant for this call.
     *  The default preserves the single-target contract of [[permissionTarget]].
     *  Tools that need multiple independent approvals override this method.
     *  @param input  Validated input produced by `validate`.
     *  @param ctx    Runtime execution context.
     *  @return       Ordered permission targets.
     */
    def permissionTargets(input: I, ctx: ExecutionContext): List[PermissionTarget] =
        permissionTarget(input, ctx).toList

    /**
     *  Executes the tool using the validated input.
     *  May perform I/O; must respect `ctx.session.rootPath` via [[agentica.shell.PathSandbox]].
     *  @param input  Validated input produced by `validate`.
     *  @param ctx    Runtime execution context.
     *  @return       Raw typed execution output.
     */
    def execute(input: I, ctx: ExecutionContext): O

    /**
     *  Converts the raw execution output to a typed [[ToolResult]] ready for [[agentica.shell.Presentation]].
     *  @param output  Raw output produced by `execute`.
     *  @param ctx     Runtime execution context for scratchpad storage.
     *  @return        Render-ready typed tool result.
     */
    def render(output: O, ctx: ExecutionContext): ToolResult
}

// ─── Common Error Codes ─────────────────────────────────────────────────────────

/**
 *  Universal machine-readable error codes used in [[ToolStatus.Err]] across all tools.
 *  Closed set; callers never hardcode string literals.
 *
 *  @param value  Persisted and rendered form of the code.
 */
enum ErrorCode(val value: String)
{
    /** Generic catch-all for unexpected I/O or runtime exceptions. */
    case InternalError extends ErrorCode("internal_error")

    /** The requested resource does not exist. */
    case NotFound extends ErrorCode("not_found")

    /** The supplied arguments fail validation. */
    case InvalidArgs extends ErrorCode("invalid_args")

    /** The resolved path escapes the workspace sandbox. */
    case PathEscaped extends ErrorCode("path_escaped")

    /** The user explicitly denied a permission request. */
    case PermissionDenied extends ErrorCode("permission_denied")

    /** Audio dependency setup is required before the tool can run. */
    case SetupRequired extends ErrorCode("setup_required")

    /** The user cancelled audio dependency setup. */
    case SetupCancelled extends ErrorCode("setup_cancelled")

    /** Audio duration exceeds the configured limit. */
    case AudioTooLong extends ErrorCode("audio_too_long")
}

// ─── Common Error Types ─────────────────────────────────────────────────────────

/**
 *  Common failure modes for file system operations.
 *  Used across all files.* tools for consistent error handling.
 */
enum FilesError
{
    /** The resolved path escapes the session workspace root. */
    case PathEscaped

    /** The file or directory does not exist at the resolved path. */
    case NotFound

    /** The user denied the permission request, or the 60 s prompt timeout elapsed. */
    case PermissionDenied

    /**
     *  An I/O exception occurred during the operation.
     *  @param message  Exception message from the underlying I/O layer.
     */
    case IoError(message: String)

    /**
     *  Converts the enum case to snake_case error code string.
     *  @return Error code in snake_case format.
     */
    def toErrorCode: ErrorCode =
    {
        this match
        {
            case PathEscaped      => ErrorCode.PathEscaped
            case NotFound         => ErrorCode.NotFound
            case PermissionDenied => ErrorCode.PermissionDenied
            case IoError(_)       => ErrorCode.InternalError
        }
    }
}
