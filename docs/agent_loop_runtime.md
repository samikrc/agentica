# Agentica Phase 2 — Agent Loop and Runtime: Technical Design

> This document is the detailed technical spec for Phase 2 of Agentica. It covers the full plan→act→observe agent loop, the virtual shell runtime, tool system, context management, permission model, and observability/debugging. It is intended to guide implementation and to record design decisions made before coding begins.
>
> **All design questions have been resolved. Decisions are recorded inline throughout the document and summarised in §10.**

---

## 1. Current State (Phase 1 Baseline)

What exists and works today:

- `AgentEngine` trait with `run(session, history, userMsg, traceId, onToken, onEvent)` signature. *(Phase 2 adds `cancelFlag: AtomicBoolean` — see §3.3.)*
- `AgentLoop`: Phase 1 stub — single `llm_stream()` call, no tool dispatch, no iteration.
- `ContextManager.assemble()`: prepends a hardcoded system prompt, returns all history as-is.
- `Routes.scala`: orchestrates the virtual thread, SSE queue, run/cancel lifecycle, and `AgentEvent` → SSE serialization. Core wiring is complete; Phase 2 adds `cancelFlag` threading, `permissionQueues`, and `POST /permissions` (see §6.2).
- `AgentEvent` enum: `IterationBoundary`, `ToolCallStart`, `ToolCallResult`, `Final`, `Cancelled`, `AgentError` — all already defined. Phase 2 adds `PermissionRequired(requestId, tool, path, options, targets)` (see §6.2).
- All `shell/` and `tools/` files exist as stub packages with TODO comments.
- `ScopeStore`, `VirtualShell`, `CommandRegistry`, `Tokenizer`, `CommandAst`, `Presentation`, `Tool` — all stubs.

Phase 2 replaces the `AgentLoop` body and fills in all stubs. `Routes.scala` receives minimal additions: `cancelFlag` parameter threading, `permissionQueues` map, and `POST /permissions` endpoint (§6.2). All other wiring is unchanged.

---

## 2. Phase 2 Scope

Phase 2 delivers the following sub-systems, in dependency order:

1. **Virtual Shell and Command DSL** — `Tokenizer`, `CommandAst`, `CommandRegistry`, `VirtualShell`, `Presentation` (§4)
2. **Tool implementations** — `files_*`, `memory_*`, `llm_*` (§5)
3. **Permissions** — `ScopeStore`, path sandboxing, UI-side permission prompts (§6)
4. **Context Management** — token-budget-aware window, oldest-first truncation (§7)
5. **Agent Loop** — multi-iteration plan→act→observe, cancellation, error recovery (§3)
6. **System Prompt** — hybrid template with substitution slots, full content spec (§8)
7. **Observability and Debugging** — log file output, log viewer UI, replay scaffolding, golden scenarios (§9)

---

## 3. Agent Loop (plan→act→observe)

### 3.1 Contract

The `AgentLoop` class continues to implement `AgentEngine`. Its `run()` signature gains one parameter: `cancelFlag: AtomicBoolean` (see §3.3). The full contract from `Routes.scala` side:

- `run()` is called on a virtual thread; it may block freely.
- It communicates progress via `onToken` and `onEvent` callbacks.
- It must emit exactly one terminal event: `Final`, `Cancelled`, or `AgentError`.
- After emitting a terminal event, it must not call `onToken` or `onEvent` again.

### 3.2 Loop Structure

*Note: the pseudocode below shows the Phase 2 textual transport (`ToolCallParser`, `[TOOL RESULT]` user turns). The shipped transport is provider-native tool calls — see §3.5 for the current dispatch sequence.*

```
AgentLoop.run(session, history, userMsg, traceId, cancelFlag, onToken, onEvent):

  assembled = ContextManager.assemble(history, userMsg, session)
  iteration = 1

  loop:
    if iteration > maxAgentLoopIterations:
      emit AgentError("max_iterations_exceeded")
      return

    if cancelFlag.get():
      emit Cancelled
      return

    emit IterationBoundary(iteration)

    llmMessages = buildLlmMessages(assembled, pendingToolResults)
    (responseText, usage) = llm_stream(llmMessages, onToken)
    record usage

    parsed = ToolCallParser.parse(responseText)

    if parsed.isEmpty or parsed is FinalAnswer:
      assistantMsg = persist(responseText)
      emit Final(assistantMsg.id)
      return

    for each toolCall in parsed:
      emit ToolCallStart(toolCall.command, toolCall.rawArgs)
      if cancelFlag.get():
        emit Cancelled
        return
      result = VirtualShell.execute(toolCall, session, traceId)
      emit ToolCallResult(toolCall.command, result.rendered, result.durationMs)
      persist tool run record

    pendingToolResults = format tool results as plain [TOOL RESULT] user turn
    append pendingToolResults to assembled context
    iteration += 1
```

### 3.3 Cancellation

**Decision (Q-1): `cancelFlag: AtomicBoolean` is added as a parameter to `AgentEngine.run()`.** The trait signature becomes:

```scala
def run(
    session:    Session,
    history:    List[Message],
    userMsg:    Message,
    traceId:    String,
    cancelFlag: AtomicBoolean,
    onToken:    String => Unit,
    onEvent:    AgentEvent => Unit
): Unit
```

Rationale: the cancel flag is a run-scoped input, conceptually identical to `traceId`. It belongs in the signature for the same reason `traceId` does. There is exactly one implementation (`AgentLoop`) and one call site (`Routes.scala`), so the blast radius is two files. The loop polls `cancelFlag.get()` between iterations and between tool calls.

### 3.4 Max Iterations

**Decision (Q-2): `maxAgentLoopIterations` is a global advanced setting in `AppSettings` / `settings.json`; it is intentionally not exposed in the Settings dialog.** Default value: **20**. The loop reads it from the injected settings at run start — it is not re-read mid-run.

The `AppSettings` model gains:
```scala
maxAgentLoopIterations: Int = 20
```

This means it is persisted in `settings.json` and loaded by `AgentLoop` on construction, but remains an advanced hand-edited setting rather than a Settings-modal control. `POST /settings` uses patch semantics so UI saves preserve it. Per-session override is deferred.

### 3.5 Tool Result Injection and Tool Call Format

**Current decision (superseding the Phase 2 text envelope):** every registered command uses one canonical `family_verb` identifier everywhere, including provider schemas, the registry, help, events, persistence, evaluation metrics, and result envelopes. For example, `files_search` is both the registered name and the provider function name. Arguments are JSON objects generated from `CommandSchema`; no name translation, `run(command=...)` wrapper, or text fallback is used.

Message list shape per iteration:

```json
{"role":"assistant","content":"I'll read the file.","tool_calls":[{"id":"call-1","type":"function","function":{"name":"files_read","arguments":"{\"path\":\"data/report.txt\"}"}}]}
{"role":"tool","tool_call_id":"call-1","content":"$ files_read path=data/report.txt\nok\n─────\n<contents>"}
```

The assistant call message and every correlated tool result are persisted, allowing session history to be replayed without reconstructing provider state. Multiple calls in one response are supported and dispatched in response order. No calls means the assistant response is final; a terminator marker is not required.

The execution sequence is:
1. Provider parses its native response into `List[NativeToolCall]`.
2. `CommandRegistry.commandFromNative` validates the function name and JSON object.
3. `VirtualShell.executeCommand` performs scratch-reference substitution, validation, execution, and presentation.
4. `AgentLoop` emits lifecycle events, persists `ToolRun`, and appends a `role=tool` result carrying the original call ID.

Malformed arguments and unknown function names produce a correlated error tool result instead of being silently dropped, allowing the model to self-correct.

### 3.6 Native Schema Generation

`CommandRegistry` is the source of truth for both execution and model-facing schemas. Each `CommandSchema` produces a `ToolSpec`; required fields come from `ArgSpec.required`. Arguments remain strings at the semantic command boundary so existing tool validation is preserved. The synthetic `help` function provides global, family, and command-level progressive discovery.

### 3.7 Final Answer Detection

*Superseded: under native tool calls a response with no `tool_calls` is the final answer; no `<done>` marker is produced or checked (§3.5). Retained below as the Phase 2 record.*

**Decision (Q-5):** The model is instructed to end its final answer with `<done>` on its own line. The loop checks for this marker after confirming no `run(...)` calls are present.

Termination logic:
1. If `ToolCallParser` finds `run(...)` calls → dispatch tools, continue loop.
2. Else if response contains `<done>` → strip the marker, persist remaining text as final answer.
3. Else (no `run()`, no `<done>`) → log a warning (`missing_terminator`), accept the response as final answer anyway (soft fallback). No error raised.

Rationale: the explicit marker is unambiguous and easy to verify in golden scenarios. The soft fallback ensures graceful degradation on non-compliant model output without breaking the user experience.

### 3.8 Scaling the Tool Catalogue

**Status: forward-looking note (not yet scheduled).**

Under native function calling, every request advertises the full `ToolSpec` list — one function per registered command, each carrying a JSON-schema parameter object — and the payload is re-sent on **every loop iteration**, not just the first. This is correct and simplest while the catalogue is ~15 commands, but its cost grows linearly with tool count, and Phase 3–5 will add `browser_*`, `vision_*`, `audio_*`, and office-document tools.

Pressure points as the catalogue grows:

- Schema tokens are part of every prompt and count against `contextBudgetTokens`; ~30+ full schemas can consume a meaningful fraction of an 8K local context.
- Very long tool menus degrade call quality on some local models (wrong or unneeded function choices).

Mitigation ladder, in order of implementation effort:

1. **Slim advertised schemas** — keep every command callable but ship only name + one-line description + required-args-only schema in `tools`; full argument specs remain discoverable through the `help` function. `CommandRegistry` already separates the compact index (`helpIndex`) from the full spec (`ToolSpec`), so this is a serialization choice, not a redesign.
2. **Advertise a subset, accept all** — send only a core or task-relevant subset in `tools` while `commandFromNative` keeps validating against the whole registry, so an unadvertised-but-valid call still dispatches. This enables per-task tool groups via a `tags`/`group` field on `CommandSchema`.
3. **Family-level functions** — collapse to one function per family (e.g., `files(operation, args)`) for models that struggle with many functions; central arg validation already lives in the registry. Trade-off: weaker provider-side schema enforcement.
4. **Tool retrieval** — embed tool descriptions and pick the top-K relevant tools per request; aligns with Phase 5 RAG. Reserved for very large catalogues (50+ tools).

Operational notes:

- Keep the serialized `tools` array order stable across requests so providers with prompt-prefix caching can amortize the repeated schema block.
- Record the serialized tools payload size in token accounting so schema growth is visible in evals.
- `help` remains the progressive-discovery path and becomes the primary schema source under slim or subset-advertising modes.

**Revisit trigger:** when the serialized `tools` payload exceeds roughly 10–15% of `contextBudgetTokens`, or when evals show call-quality degradation correlated with catalogue size.

---

## 4. Virtual Shell Runtime

### 4.1 `CommandAst`

```scala
// shell/CommandAst.scala
case class Command(
  family: String,              // e.g. "files"
  verb:   String,              // e.g. "read"
  args:   Map[String, String]  // e.g. Map("path" -> "foo.txt")
)
```

No pipelines. The FTRD §10 output-capture design (`$last`, `$1`, `$2`, ...) is realised in Phase 2 as the more focused **`$scratch/<path>` ref system** (§4.6) — path-keyed and scoped to large-output references rather than every tool result. General-purpose `$last`/`$1` variables remain deferred.

### 4.2 `Tokenizer`

Hand-written tokenizer. Input: the internal `family_verb arg=val` command string, reconstructed from native tool calls at dispatch time (the Phase 2 `run(command="...")` wrapper no longer exists).

Grammar (informally):

```
command    ::= family '.' verb { ' ' arg }
arg        ::= key '=' value
value      ::= bare-word | '"' quoted-string '"'
bare-word  ::= [^ \t=]+
quoted-string ::= any chars except unescaped '"', with \" as escape
```

Tokenizer stages:
1. Split on `=` to find key boundaries.
2. Detect quoted vs. bare values.
3. Handle escaped quotes (`\"`) within quoted values.
4. Return `Right(Command(...))` or `Left(ParseError(...))`.

Error cases to handle: missing verb, missing `=`, unclosed quote, unknown family (detected at dispatch time, not parse time).

Unit tests: parse all valid forms, all error cases, embedded newlines in quoted values, multi-word quoted values.

### 4.3 `CommandRegistry`

Central registry: all tools register here. It is the **only** place that enumerates the full tool list.

```scala
// shell/CommandRegistry.scala
trait CommandRegistry:
  def dispatch(cmd: Command, ctx: ExecutionContext): ToolResult
  def helpIndex: String              // one line per family — used in system prompt
  def helpFor(family: String, verb: String): String  // full schema + examples
  def allSchemas: List[CommandSchema] // for replay test JSON generation
```

`ExecutionContext` carries the run identity (`session`, including `rootPath` and `id`, plus `traceId`), the run event sink, grouped collaborators (`permissions`, `data`, `models`), optional token accounting, and an immutable `runtimeSettings` snapshot. Permission state and prompt coordination are grouped under `permissions`; scratchpad, memory, and indexed retrieval under `data`; constructed LLM/VLM providers under `models`; tool-facing user configuration is grouped by feature under `runtimeSettings` rather than added as new top-level context arguments.

All tools are registered at application startup in `BackendServer.scala`, then injected into `VirtualShell`.

### Startup maintenance

`BackendServer` runs `StartupMaintenance` after all stores are initialized and before the HTTP server starts. Tasks run in registration order, each under a per-task timeout. A task failure or timeout is logged and does not prevent later tasks or backend startup.

The first registered task is `EphemeralWorkspaceCleanupTask`:

- removes ephemeral workspaces older than 7 days of inactivity, using `max(workspace.lastUsedAt, session.updatedAt)`;
- removes orphaned workspaces whose session no longer exists;
- removes workspace directories for sessions that are no longer ephemeral;
- tolerates a workspace without `downloads/`;
- never prevents startup when one workspace cannot be deleted.

Cleanup runs only at startup. It does not schedule background work or perform network checks. If an expired workspace belongs to a session that is used again, `Routes.ensureWorkspace` recreates it on demand.

### 4.4 `VirtualShell`

Entry point called by `AgentLoop`:

```scala
// shell/VirtualShell.scala
class VirtualShell(registry: CommandRegistry):
  def execute(rawCommand: String, ctx: ExecutionContext): AgentResponse
```

Internal flow:
1. `Tokenizer.parse(rawCommand)` → `Command` or parse error.
2. `registry.dispatch(cmd, ctx)` → `ToolResult`.
3. `Presentation.render(cmd, toolResult)` → `AgentResponse`.

All three stages return `Either`-style results; errors propagate as structured `AgentResponse` with `error:` status.

### 4.5 `Presentation` Layer

Converts a typed `ToolResult` into the `AgentResponse` text envelope:

```
$ files_read path=foo.txt
ok
─ size: 1.2 KB · lines: 47 · truncated: false
─────
<body>
```

Rules:
- Line 1: command echo — always `$ family_verb arg1=val1 arg2=val2`.
- Line 2: `ok` or `error: <code>`.
- Metadata lines prefixed with `─`.
- Body (if any) separated by `─────`.
- Binary content → `<binary N KB mime/type>` placeholder.
- Errors: always include `─ hint: ...` and `─ try: ...` lines.

**Decision (Q-6):** Body budget is a **fixed constant of 15000 characters** (~4K tokens), sufficient for any local model with ≥4K context window. This is a named constant in `Presentation.scala` (`BODY_BUDGET_CHARS = 15000`), not a user-configurable setting. When the body exceeds this limit, the presentation layer routes the full content to the `SessionScratchpad` (§4.7) instead of truncating.

**Why 15000 (history).** Raised from 8000 on 2026-10-13 for eval quality: the doc-eval
document was 9,981 chars — 25% over the 8K budget — so every model's first `files_read`
returned only metadata plus a `$scratch/` ref, and answers were built entirely from
`files_search` snippets. Candidate models advertise ≥100K context and 15K chars is ~3.75K
tokens, so the inline limit was raised rather than working around it; bodies over 15K still
take the `ScratchRef` path. The cost to watch: `AgentLoop` accumulates every tool result of
a run in `toolResultTurns`, outside the history budget, so larger inline bodies multiply
across iterations — see `docs/serving_optimization.md` for the context-sizing implication.

Overflow response shape:

```
$ files_read path=big_report.txt
ok
─ size: 120 KB · lines: 4821 · stored: $scratch/data/big_report.txt
─ hint: content too large for context; use targeted tools to query it
─ try: files_search query="your term" path=big_report.txt
─ try: files_read path=big_report.txt lines=1-50
─ try: llm_summarize text=$scratch/data/big_report.txt
```

### 4.6 Scratchpad — `SessionScratchpad`

A **run-scoped, in-memory content cache** that holds full tool output bodies too large for the context window. Entries are keyed by source path (not a sequence number), so the same file resolves to the same ref across all iterations of one agent turn; file-backed refs are re-hydrated from disk in later turns (§7.5.10).

```scala
// shell/SessionScratchpad.scala
case class ScratchEntry(
  content:      String,   // full text content
  sizeBytes:    Long,
  lineCount:    Int,
  sourcePath:   String,   // relative to rootPath, e.g. "data/report.txt"
  lastModified: Long,     // file's lastModifiedTime at read time (epoch ms)
  storedAt:     Long      // System.currentTimeMillis — for LRU eviction
)

class SessionScratchpad:
  private val MAX_ENTRIES = 20
  private val entries = mutable.LinkedHashMap[String, ScratchEntry]()
  private val computedCounter = AtomicInteger(0)

  def store(path: String, entry: ScratchEntry): String  // returns "$scratch/<path>"
  def get(ref: String): Option[ScratchEntry]            // resolves "$scratch/<path>"
  def isStale(path: String, currentModified: Long): Boolean
  def nextComputedKey(): String                         // returns "__result_N__"; N increments per call
  private def evictOldestIfFull(): Unit
```

**Lifecycle**: one `SessionScratchpad` per **agent run** (one user message → one agent turn), created in `AgentLoop` before the iteration loop and shared by every iteration of that run. It is not persisted: a new run starts with an empty pad, and the `__result_N__` counter restarts at 1. Lost on backend restart — the agent re-reads files on the next turn (graceful degradation). Eviction keeps at most 20 entries and is **true LRU** (position refreshes on `get`/re-`put`) as of AG-31; earlier behavior was insertion-ordered.

**Staleness**: when `files_read` is called for a path already in the scratchpad, `isStale()` compares the file's current `lastModifiedTime` against the stored value. If stale, the entry is replaced. If fresh, the existing ref is returned without re-reading.

**Substitution pass**: the tokenizer/executor resolves `$scratch/<path>` refs in any argument value before dispatching to the tool. The tool receives the full `String` content directly — it never sees the ref. This means `llm_summarize text=$scratch/data/report.txt` passes the full content straight into `LLMProvider.complete()` without it ever appearing in the agent's conversation history.

**Scope**: `ExecutionContext` carries a reference to the current run's `SessionScratchpad`.

### 4.7 Automatic Scratchpad Chaining

**Problem:** The scratchpad overflow path in §4.6 fires only when a tool body exceeds `BODY_BUDGET_CHARS`. Small and medium outputs are returned inline — the model receives plain text in the `[TOOL RESULT]` block with no stable `$scratch/` ref. To chain that output into a subsequent tool call (e.g. pass search results to `llm_summarize`) the model would have to copy-paste the text into an argument value, which is fragile for anything beyond trivial content and bloats conversation history.

**Solution:** Every tool result is stored in the `SessionScratchpad` automatically, regardless of size. No opt-in argument is needed. The scratchpad uses two key tracks:

- **Path-keyed** (file reads): key is the source file path relative to the workspace root, e.g. `data/report.txt`. Enables staleness detection across turns — re-reading the same file returns the same ref if the file is unchanged.
- **Counter-keyed** (computed results): key is `__result_N__` where `N` is a monotonically-increasing integer from `SessionScratchpad.nextComputedKey()`. Used for search matches, `llm_*` outputs, and any tool result with no natural file-path key.

**Response shape — small result** (body ≤ 15000 chars): return the inline content as normal, plus a `stored:` metadata line so the model has the ref without re-reading:

```
$ files_read path=src/config.py
ok
─ size: 2.1 KB · lines: 67 · stored: $scratch/src/config.py
─────
<full file content inline>
```

**Response shape — large result** (body > 15000 chars): scratchpad ref only, no inline body (unchanged from §4.6 overflow behaviour):

```
$ files_read path=big_report.txt
ok
─ size: 120 KB · lines: 4821 · stored: $scratch/data/big_report.txt
─ hint: content too large for context; use targeted tools to query it
─ try: files_search query="your term" path=big_report.txt
─ try: files_read path=big_report.txt lines=1-50
─ try: llm_summarize text=$scratch/data/big_report.txt
```

**Example — chain a small file read into a summarise step** *(transcript lines show the Phase 2 textual call syntax; under native calls the model emits `files_read`/`llm_summarize` function calls and results arrive as `role=tool` messages — the scratchpad mechanics are unchanged)*:
```
files_read path=src/config.py
→ [tool result]
  $ files_read path=src/config.py
  ok
  ─ size: 2.1 KB · lines: 67 · stored: $scratch/src/config.py
  ─────
  <file content>

llm_summarize text=$scratch/src/config.py
```

**Example — chain search results into a summarise step:**
```
files_search query="revenue,growth" path=reports/
→ [tool result]
  $ files_search query="revenue,growth" path=reports/
  ok
  ─ matches: 12 · files: 3 · stored: $scratch/__result_1__
  ─────
  <match lines>

llm_summarize text=$scratch/__result_1__
```

**Implementation changes:**
- `Tool.render()` gains a `ctx: ExecutionContext` parameter so the render stage can access the scratchpad directly: `def render(output: O, ctx: ExecutionContext): ToolResult`.
- `FilesRead.render()`: always calls `ctx.data.scratchpad.store(sourcePath, entry)`; for bodies ≤ 15000 chars returns `ToolBody.Inline` with a `stored:` metadata entry alongside the inline content; for large bodies returns `ToolBody.ScratchRef` as before.
- `FilesSearch.render()`: calls `ctx.data.scratchpad.store(ctx.data.scratchpad.nextComputedKey(), entry)` and returns the counter-keyed ref in metadata alongside inline content (if small) or as a `ScratchRef` (if large).
- `[SCRATCHPAD]` section in `system_prompt.txt` updated to tell the model that all results include a `stored:` ref passable to any compatible tool argument. No `[CHAINING]` section needed.

**Non-changes:** `VirtualShell.resolveRefs`, `Tokenizer`, `ToolCallParser`, `AgentLoop` — all unchanged.

### 4.8 `AgentResponse` and `ToolResult`

```scala
// Execution layer output — typed
case class ToolResult(
  status:   ToolStatus,  // Ok | Error(code, message)
  metadata: Map[String, String],
  body:     Option[ToolBody]  // FileContent | MemoryValue | SummaryText | ...
)

enum ToolStatus:
  case Ok
  case Err(code: String, message: String, hints: List[String], trySuggestions: List[String])

// Presentation layer output — text ready for LLM
case class AgentResponse(text: String, durationMs: Long)
```

Error code set (closed): `not_found`, `permission_denied`, `invalid_args`, `path_escaped`, `cancelled`, `internal_error`.

---

## 5. Tool Implementations

### 5.1 `Tool` Trait

```scala
// tools/Tool.scala
trait Tool[I, O]:
  def name: String      // "files_read"
  def schema: CommandSchema
  def validate(args: Map[String, String]): Either[ArgError, I]
  def execute(input: I, ctx: ExecutionContext): O
  def render(output: O, ctx: ExecutionContext): ToolResult
```

The `validate → execute → render` pipeline is the contract. `VirtualShell` calls them in sequence; each stage is independently testable.

**Path resolution rule** (applies to all file-touching tools): every `path=` argument is resolved against `ctx.session.rootPath` using `Path.of(rootPath).resolve(argPath).normalize()`, then checked that the resolved path `startsWith(rootPath)`. If not: return `ToolStatus.Err("path_escaped", ...)`. This logic lives in a single shared `PathSandbox` utility, not per-tool boilerplate.

### 5.2 `files` Family

| Command | Args | Returns |
|---|---|---|
| `files_read` | `path`, `lines` (optional range, e.g. `1-50`) | File text content; always stored in `SessionScratchpad` (path-keyed); inline body + `stored:` ref if ≤15000 chars; ref only if larger |
| `files_write` | `path`, `content` | Confirmation + bytes written |
| `files_list` | `path` (optional), `recursive` (default false), `all` (dotfiles, default false), `depth` (default 3), `pattern` (glob filter) | Indented tree listing with size and date per file |
| `files_search` | `query`, `path` (optional), `recursive` (default true), `ignore_case` (default false), `lines_context` (default 2), `max_matches` (default 50), `include` (glob), `regex` (default false) | Grep-style matches; always stored in `SessionScratchpad` (counter-keyed `__result_N__`); inline body + `stored:` ref if ≤15000 chars; ref only if larger. *(Hybrid ranked search supersedes this contract — see §7.5.)* |
| `files_stat` | `path` | File size, modified time, type |

**`files_write` is a sensitive (mutating) tool** — subject to permission scope check before execution (§6).

**Decision (Q-7):** Both tools are grep/ls-style, implemented with `java.nio.file` APIs (no subprocess, no shell). `files_search` uses a line-by-line scan with `PathMatcher` for `include` glob filtering. `files_list` uses `Files.walk()` with depth cap. Index-based search is Phase 5.

`files_search` output shape (in `AgentResponse` envelope):
```
$ files_search query="revenue" path=reports/ lines_context=2
ok
─ matches: 7 · files: 3 · truncated: false
─────
reports/q3.txt:15:> Total revenue grew 12% YoY
reports/q3.txt:14:  Total revenue grew 12%
reports/q3.txt:16:  compared to prior quarter
---
reports/annual.txt:42:> Revenue: $4.2M
```

`files_list` output shape:
```
$ files_list path=src/ recursive=true depth=2
ok
─ entries: 12 · dirs: 3 · files: 9
─────
src/
  main.py          4.2 KB  2025-05-01
  utils/
    helpers.py     1.1 KB  2025-04-28
  tests/
    test_main.py   0.8 KB  2025-05-01
```

Binary files encountered during search are skipped with a `<binary file skipped>` note. Results exceeding `max_matches` or the 15000-char body budget route to the scratchpad as normal.

### 5.3 `memory` Family

Session-scoped key-value store. Memory entries are persisted in SQLite per session.

| Command | Args | Returns |
|---|---|---|
| `memory_set` | `key`, `value` | Confirmation |
| `memory_get` | `key` | Stored value or not_found |
| `memory_list` | (none) | All keys for this session |

Schema additions needed to `session` DB: `memory_entries(session_id, key, value, updated_at)`.

**Decision (Q-8):** Session-scoped only in Phase 2. `MemoryStore` is a trait backed by SQLite with `sessionId: Option[String]` — `None` means global, but only `Some(sessionId)` is used in Phase 2. Phase 6 adds `scope=global` to the tool surface without structural change.

### 5.4 `llm` Family

Utility tools that make a **nested, non-streaming** LLM call (via `LLMProvider.complete()`). These are tools the agent can call as processing steps within a run — not the primary conversational call.

| Command | Args | Returns |
|---|---|---|
| `llm_summarize` | `text` (string or `$scratch/<path>` ref) | Summary paragraph |
| `llm_extract` | `text` (string or `$scratch/<path>` ref), `fields` | JSON with extracted field values |
| `llm_classify` | `text` (string or `$scratch/<path>` ref), `labels` | Selected label + confidence |

`$scratch/<path>` refs are resolved by the substitution pass before the tool executes. The full content goes directly into `LLMProvider.complete()` — never into the agent's conversation history.

**Decision (Q-9):** Same `LLMProvider` instance as the main conversation, but each `llm_*` tool call constructs a **fresh, isolated message list** — it does not share or append to the agent's conversation history. The tool call is effectively a stateless completion: `LLMProvider.complete(List(systemMsg, userMsg))` where `userMsg` contains the tool's input (e.g., the text to summarise). No session ID is passed; no messages are persisted to `MessageStore`.

This avoids cross-contamination between the tool sub-call and the main conversation context. Token usage is recorded via `TokenAccounting.record`, building the value with an `LLMCallUsage` constructor whose `kind` distinguishes it from main-loop calls (add a new `LLMCallKind` for these calls; the `tool` field carries the tool name). Separate model routing is a Phase 3+ concern.

### 5.5 `help` Command

A special command (not a `Tool[I,O]`) handled directly in `CommandRegistry`:

```
help                 → helpIndex (one line per family)
help files           → all verbs for files family
help files_read      → full arg schema + example for files_read
```

Output is in the `AgentResponse` envelope with `ok` status and body containing the help text. The system prompt references `help` as the discovery mechanism.

---

## 6. Permission Model

### 6.1 Scope Representation

```scala
// permissions/ScopeStore.scala
case class Grant(
  id:        String,
  sessionId: Option[String],  // None = global
  toolSet:   String,          // "files_write", "files_*", etc.
  pathPrefix: Option[String], // None = any path
  ttl:       GrantTTL
)

enum GrantTTL:
  case Once          // consumed on first use, then deleted
  case ForSession    // valid while session is active
  case Always        // persisted indefinitely
```

Stored in SQLite table `permission_grants`. Checked before any `execute()` call on a sensitive tool.

Sensitive tools include filesystem writes and document conversions, `web_fetch` outbound destinations and document downloads, and `memory_set` writes. `memory_get` and `memory_list` remain ungated.

`GrantDecision` carries the user's response from the modal back to the suspended agent run:

```scala
enum GrantDecision:
  case Granted(ttl: GrantTTL, pathPrefix: Option[String])
  case PerTarget(decisions: List[PermissionTargetDecision])
  case Denied
```

### 6.2 Check Flow

**Decision (Q-10): Option A — SSE-based run suspension with UI modal.**

```
VirtualShell.execute(cmd, ctx):
  if tool.isSensitive:
    grant = ScopeStore.check(cmd, ctx)
    if grant.isEmpty:
      result = ctx.permissionCoordinator.request(tool, path, grantOptions, emitEvent)
      // emits AgentEvent.PermissionRequired(requestId, tool, path, grantOptions, targets) and waits up to 60s
      if result == Denied or timeout:
        return AgentResponse(error: permission_denied)
      else:
        ScopeStore.store(result.grant)
        // fall through to execute
```

Flow:
1. Agent loop hits a sensitive tool with no existing grant.
2. `PermissionCoordinator` registers a fresh future and emits `AgentEvent.PermissionRequired(requestId, tool, path, List[GrantTTL], targets)` over SSE. Each target carries a stable key, label, kind, optional full URL, and optional warning reason.
3. The agent virtual thread blocks on that request's `CompletableFuture[GrantDecision]` with a **60-second timeout**.
4. Frontend receives the SSE event, stores `requestId`, and shows a modal dialog. A single ordinary target uses **Allow once / Allow for session / Allow always / Deny**, with session approval visually primary. Multiple targets — or any suspicious URL — use one radio group per target plus **OK/Cancel**; Cancel denies everything. The full URL is hidden behind a collapsed disclosure arrow.
5. User responds → frontend calls `POST /permissions/:runId { requestId, decision, ttl, pathPrefix }` for a uniform decision, or the same endpoint with `targets: [{key, ttl}]` for independent decisions. An explicit top-level `denied` always wins, even when `targets` is present.
6. Backend resolves the exact `(runId, requestId)` future; duplicate completion returns 409 and unknown requests return 404.
7. If timeout expires with no response → `permission_denied` returned gracefully; loop continues.

`AgentEvent` gains a new case:
```scala
case PermissionRequired(
  requestId: String,
  tool: String,
  path: Option[String],
  options: List[String],
  targets: List[PermissionPromptTarget]
)
```

`Routes.scala` gains:
- `PermissionCoordinator` registry: `TrieMap[(runId, requestId), CompletableFuture[GrantDecision]]`
- `POST /permissions/:runId` endpoint: resolves the exact request future without removing it before coordinator cleanup.

A tool may declare several independent targets through `Tool.permissionTargets`. The middleware collects every target with no covering grant and asks once. Legacy uniform approvals apply one TTL to every target; per-target responses can choose a different TTL for each. Any denied target prevents dispatch for the current call, while targets explicitly approved in the same response are still recorded for future use. `web_fetch`, for example, can require a domain grant, a `downloads` grant for document persistence, and a suspicious-URL grant for the same call.

Targets may carry a `defaultPrefix`. When a uniform response omits `pathPrefix` (the current single-target UI sends `null`), the middleware records that prefix so the grant covers only the approved target. Per-target responses likewise use each target's default prefix. Domain and memory targets use this to keep grants target-specific instead of accidentally becoming tool-wide.

### 6.4 Outbound web and memory gating (AG-78 Layer 2)

- **First-seen domains:** every `web_fetch` call requires a grant keyed by exact scheme and host, e.g. `https://example.com/`. A leading `www.` is folded, so `www.example.com` and `example.com` share a grant. The prompt shows the domain, the grant buttons name it, and **Allow for session** is the visually primary action. The full URL is available behind a collapsed disclosure arrow. Other subdomains remain separate unless a trusted-domain entry covers them.
- **Trusted domains:** `web.trusted_domains` is a user-global list. An entry covers itself and its subdomains; `evil-example.com` does not match `example.com`.
- **Popular domains:** the embedded Tranco top-10,000 seed suppresses the domain prompt for exact popular hosts. It is enabled by default, lazy-inflated from `web/tranco-top-10k.csv.zip`, and never trusts arbitrary subdomains of a popular registrable domain. Source/list ID and licensing caveats are recorded in `web/TRANCO-NOTICE.txt`.
- **User-named domains:** domains explicitly written in any user message in the session are trusted for that session only. Absolute URLs and bare host names are accepted; file names such as `report.pdf` are ignored.
- **Combined review card:** a document fetch that needs both a domain and `downloads` approval asks once, but shows independent radio controls for each target. Domain defaults to session approval; download defaults to once. **OK** applies the selected per-target decisions; **Cancel** denies every target.
- **Research mode:** a per-session toggle in the chat header allows all public web domains without domain prompts. Enabling it requires an explicit confirmation warning; it persists in `sessions.research_mode`, and it does not disable SSRF/redirect checks, suspicious-URL approval, or document-download approval.
- **Redirects:** the initial scheme and host are approved before dispatch. Every redirect is validated again; a redirect to a different scheme or host fails with a structured error instead of silently inheriting the original grant. Fetch the final URL explicitly to approve it.
- **Exfiltration friction:** `URLRisk` inspects decoded path and query values for long opaque tokens and distinctive workspace text. A match adds a suspicious-URL target. Its warning card is deny-by-default and offers only **Allow once**; the backend clamps even a legacy session/always decision for this target to `Once` because the grant key is host-wide. The warning label shows host and reason without the suspected value; the complete URL remains inspectable behind the collapsed disclosure. Signed URLs and long identifiers can trigger false positives.
- **Memory writes:** `memory_set` requires a grant keyed by `SHA-256(key)`, displayed as `session memory key '<key>'`. Different keys do not share grants. A `Once` grant is consumed after a successful write.
- **Limits:** these controls add user-visible friction around outbound actions and persistence. Popularity is not a security signal: a compromised popular site can still serve injected content, and shared-hosting subdomains are deliberately not covered by the popular list. These controls do not stop an injected instruction from being followed within an already-approved domain, and they do not classify content semantically.

### 6.3 Path Sandboxing

Enforced in `PathSandbox` utility (not per-tool):
- Resolve `path` against `session.rootPath`.
- Reject if resolved path does not start with `rootPath`.
- Reject if `rootPath` is null/empty (session has no workspace configured).

This check runs before the permission scope check.

---

## 7. Context Management

### 7.1 Current State

`ContextManager.assemble()` returns `[systemPrompt] + allHistory` with no truncation. This works for short sessions but will overflow the model's context window on longer ones.

### 7.2 Token Budget Strategy

Phase 2 `ContextManager` needs:

1. **Token estimation**: a fast approximate token count for each message. For Phase 2, use `text.length / 4` as a rough estimate (1 token ≈ 4 chars). A tiktoken-compatible counter can be added later.
2. **Budget-aware window**: given a configurable `contextBudget` (e.g., 8000 tokens for the messages, leaving headroom for the system prompt and the next LLM completion), include messages from the most recent backwards until the budget is exhausted.
3. **System prompt**: always included regardless of budget.
4. **Current user message**: always included.
5. **Tool result messages**: always included if they are part of the current run's loop (they're ephemeral and essential for the current turn).

**Decision (Q-11):** `contextBudgetTokens: Int = 8000` added to `AppSettings` as an advanced hidden setting rather than a raw Settings-dialog token box. Conservative default (8000) is safe for smallest common local models (Mistral 7B at 4K–8K window); users with 32K+ models raise it once. Token estimation uses `text.length / 4` (fast, good enough for windowing). Model-derived context length is not used — unreliable for local providers.

Priority within the budget (highest to lowest):
1. System prompt — always included, outside the budget.
2. Current user message — always included.
3. In-flight tool result messages for the current run — always included.
4. Historical messages — included newest-first until budget is exhausted; oldest are silently dropped. Truncation logged at `TraceLogger.debug`.

### 7.3 Summarization

**Decision (Q-12): Deferred to Phase 5.** Dropped messages are silently discarded. No summary injection in Phase 2.

Rationale: summarization requires an extra `llm_*` call mid-assembly, adding latency and tokens on every turn once the window fills. The `SessionScratchpad` mitigates the main content-loss problem for file reads; `memory_*` handles deliberate facts. For short-to-medium personal assistant tasks the window won't fill. Phase 5 (RAG + long autonomous runs) is the right time to add summarization.

### 7.4 Workspace File Context (RAG Deferral)

The task list includes "Decide how workspace files enter context." For Phase 2, workspace files enter context only via explicit `files_read` tool calls issued by the agent. Proactive file injection (embedding-based retrieval, RAG) is Phase 5. The Phase 2 decision to document: *files enter context on demand via agent tool calls, not via automatic injection.*

*Superseded in part by §7.5: ranked lexical retrieval over workspace and stored content lands in Phase 6 (AG-31), while semantic/embedding retrieval remains deferred (§7.5.13).*

### 7.5 Retrieval — Hybrid Lexical Search (AG-31, Phase 6)

#### 7.5.1 Problem

Two retrieval failures dominate doc-eval:

1. **No ranking.** `files_search` is an unranked regex line scan (§5.2); results arrive in walk order, so the two passages that matter are buried among dozens of incidental matches.
2. **No way to query stored content.** Bodies above `BODY_BUDGET_CHARS` land in the `SessionScratchpad`, but the only way to consume a `$scratch/` ref is to re-inline the entire content as a tool argument (§4.6 substitution pass). A 150 KB document is therefore either unreadable or re-inlined whole.

Agents compensate by looping: 15–20 iterations of read/search/read, often on data that is not present at all.

#### 7.5.2 Decisions (locked)

1. **Split by lexical vs semantic, not grep vs FTS.** Grep (exact substring: numbers, IDs, table cells) and BM25 (tokenized ranked: prose) are two *arms of one lexical capability*; the tool fuses them. Semantic retrieval is a separate capability (§7.5.13).
2. **One lexical search tool.** `files_search` gains a ranked arm and a `scope` dimension; there is **no** separate `scratch_search` tool.
3. **No duplicate full text in the database.** The FTS5 table stores chunk text as its own content (required for `snippet()`); everything else is metadata.
4. **Budget-driven paging.** Page size = the number of hits that fit the character budget, capped by `limit`. Output reports `Displaying: N of M`; when more hits remain, a one-line continuation note carrying the exact next call precedes the hits — phrased as lower-relevance for the ranked arms — and the body ends on the last hit, so the trailing content is evidence rather than an invitation to keep paging.
5. **Indexing is incremental refresh-on-search** — no build trigger, no background indexer, no startup crawl.
6. **Fast text-layer indexing first, VLM conversion on demand** — see §7.5.6 and §7.5.7.
7. **Re-indexing is gated by `(mtime, size)`** — unchanged files cost one metadata lookup.

#### 7.5.3 Corpus model

One chunk table with two kinds of rows:

| | `kind = workspace` | `kind = stored` |
|---|---|---|
| Source | crawled workspace files | `SessionScratchpad` entries (index-on-write) |
| `source_path` | path relative to workspace root | scratch key (`data/report.md` or `__result_N__`) |
| `session_id` | NULL (shared across sessions) | owning session |
| Lifetime | persistent, refreshed by mtime | purged on eviction; computed keys purged at run end; session delete purges all |
| Selected by | `scope=workspace` (default) | `scope=stored` |

The pad's `__result_N__` counter restarts every run (§4.6), so computed rows are keyed `(session_id, run_id, key)` to avoid cross-turn collisions. File-backed stored rows are keyed by path and survive restarts; their refs re-hydrate by re-reading the file (§7.5.10).

#### 7.5.4 Index schema

- **`chunk_fts`** — FTS5 virtual table: `text` (indexed), plus unindexed `kind, session_id, run_id, source_path, chunk_index, start_line, end_line`. Tokenizer `unicode61` with `remove_diacritics 2`. No stemming: business corpora are dominated by numbers, tickers, and identifiers where stemming hurts precision. If doc-eval later shows morphology-driven misses ("decelerate"/"deceleration"), add a `porter` companion table rather than switching.
- **`chunk_meta`** — `(kind, session_id, run_id, source_path)` → `last_modified, size_bytes, line_count, chunk_count, indexed_at, replaced_by`. No text.
- **Index availability probe** — `init()` creates the FTS5 table and runs a `MATCH` smoke query; failure disables the ranked arm with a logged warning instead of failing at first search. (`sqlite-jdbc` bundles FTS5; the probe guards against future driver changes.)

#### 7.5.5 Chunking

~60 lines per chunk, 10-line overlap, split preferentially at blank lines so table rows and paragraphs stay together. Deterministic `chunk_index` per path; re-index = delete-by-path then insert. Chunking is a pure function over `(path, text)` — independently testable.

#### 7.5.6 Indexing — refresh-on-search

There is no build phase. Each `scope=workspace` search performs an incremental refresh of its target scope first:

1. **Enumerate** every candidate in the scope (`path=` subtree, or workspace root), skipping filtered entries (§7.5.8). Discovery is metadata-only for known extensions — unknown and extensionless files cost one bounded sniff of their leading bytes (§7.5.8), never a full read — so the walk is cheap even for large trees.
2. **Classify** each candidate against the persisted metadata in memory. Currency includes the supersede state: a row is current only when `(mtime, size)` matches *and* its `replaced_by` alias matches reality, so deleting a converted `.md` re-indexes the raw document rather than leaving it permanently empty.
3. **Index** the files that need work, ordered **never-indexed first, then stalest** (`indexed_at` ascending), under a soft time budget (~2–3 s; calibrated by benchmark, not guessed).
4. **Purge** rows for paths no longer present in the walked set.
5. **Search** (grep arm over the scope; BM25 arm over the index).

Discovery and indexing are separate phases deliberately: because current files cost only a map lookup, every pass considers the *whole* scope and never-indexed files are always prioritised. An early design truncated discovery at 5,000 files/50 MB mid-walk, which — filesystem walk order being stable — starved everything past the prefix permanently. `pending` counts only files that still need work (never-indexed or stale), not merely unexamined ones.

Steady state for the target use case (10–20 files): the first search indexes everything; later searches do a stat-walk and find nothing changed. Cost is milliseconds.

If the budget is exhausted, results are returned from the partial index with honest metadata — `index: partial · indexed: N · pending: M`. Stale-first ordering means the *next* search continues rather than restarting, so repeated searching converges. The agent is never blocked, and it can narrow with `path=` to prioritize.

`mode=exact` skips the refresh entirely: it is the grep-only escape hatch and pays no indexing cost.

Progress is reported opportunistically via `AgentEvent.ToolProgress` (§9.2) as `Indexing: N / M files`, but nothing depends on the progress channel; the budget bounds worst-case latency regardless. (The `tool_progress` indicator's reliability is a separate, known issue tracked in the tasklist.)

#### 7.5.7 Document formats — text layer first, VLM on demand

The indexer **never invokes the VLM**. Three distinct costs, only one of which is indexing:

| Step | Typical cost | In index path |
|---|---|---|
| PDF/DOCX/PPTX → `.md` via VLM (`files_read_*_to_markdown`) | ~1 s/page → 50 s for a 50-page doc | **No** — agent-driven, unchanged |
| Text extraction from the raw document (PDFBox text layer, POI) | tens–hundreds of pages/s | **Yes** (raw docs) |
| Chunk + FTS5 insert of existing text | ~1–5k chunks/s | **Yes** |

Raw documents are indexed from their text layer so the corpus is searchable immediately — including PDFs the agent has never opened, which is the discovery problem AG-31 exists to fix. Vision-only content (charts, scanned pages) is absent until conversion, which is the deliberate trade: convert only the files that matter.

**Supersede rule.** When a converted sibling exists (`<stem>.md` next to `<stem>.pdf`, at least as new as the source, and itself indexable — a sibling over the size cap never supersedes, since neither arm could serve it), the raw document's rows are purged and only the `.md` is indexed — one authoritative source per document, no double-counting in BM25. The purge and the `chunk_meta.replaced_by` alias are written atomically, so `path=<stem>.pdf` always resolves through the alias to the `.md`; otherwise the model would search a path with no rows. The same rule applies to DOCX/PPTX. Currency checks include the alias state: when the `.md` is deleted or goes stale, the document is re-indexed from its own text layer and the alias cleared (a plain content write always clears `replaced_by`). Direct `path=<doc>` redirection applies the same freshness rule, so a stale `.md` never shadows the document.

#### 7.5.8 File filters

- **Binary detection:** content sniff of the first 8 KB (NUL byte → skip). Known text extensions are a fast classification path only; unknown and extensionless files (`.rs`, `.toml`, `Dockerfile`, scripts) are sniffed rather than excluded, in both the indexer and the grep arm.
- **Size cap:** 2 MB per file, plus a per-file chunk cap (~2,000 chunks).
- **Skip directories:** `.git`, `node_modules`, `target`, `build`, `dist`, `.venv`, `venv`, `__pycache__`, `.idea`, `.gradle`, and Agentica's `*_debug/` image directories.
- **Symlinks:** not followed. **Dotfiles and hidden directories:** any root-relative path segment starting with `.` is skipped, in both the indexer and the exact arm — `.aws/credentials` is excluded even though its leaf name is visible.
- **Walk safety cap:** 5,000 candidates per refresh. Extraction cost is governed by the time budget, not a byte cap — walking reads no content. Hitting the file cap marks the pass `index: partial`.

#### 7.5.9 Read path

1. **Query preparation.** Split terms; build a grep pattern (literal OR, or raw regex when `regex=true`); build an escaped FTS5 `MATCH` expression — every bare term is emitted as a quoted token (`"term"`, or `"term"*` for prefix matching on terms ≥ 4 chars), so uppercase `AND`/`OR`/`NOT` in user input become literal tokens and can never produce a syntax error. Quoted user phrases are emitted as contiguous FTS5 phrases instead — see 2a. The ranked arm is additionally failure-isolated: an index or expression error degrades to no ranked hits rather than discarding exact-arm results.
2. **Semantics — phrase/AND first, OR only when empty.** For bare multiword queries, run the contiguous-phrase and AND passes; the OR fallback fires only when every precise pass returns nothing — never merely because they produced fewer hits than a page, which would dilute precise answers with weak matches. Rationale: never return empty when something matches, without diluting the common case. (FTS5's default for space-separated terms is AND; the expression is built by us.)
2a. **Quoted phrases are required, in both arms.** Inner quotes (`\"Exhibit 4\"`) make the complete contiguous phrase mandatory: the exact arm matches it with token boundaries (so `Exhibit 40` is not a hit) and the ranked arm issues only the FTS5 phrase pass with no AND/OR fallback over the individual words — a quoted phrase returns nothing when the contiguous phrase is absent. Repeated words are preserved (`"very very good"` does not collapse to `very good`). Commas mark alternatives that may mix quoted phrases and bare terms (`"Exhibit 4", "revenue growth"` or `"revenue growth", margins`): each quoted phrase stays a contiguous FTS5 phrase in the OR expression and each bare term stays a loose token, so phrase tokens never leak into the loose pool. Quoted phrases mixed with other terms *without* commas are rejected at validation as ambiguous.
3. **Grep arm.** Bounded scan of the scope; exact matches score 1.0.
4. **Fusion.** Reciprocal rank fusion, `1/(60 + rank)` per arm; a hit found by both arms wins. Overlapping ranges from the same source are merged, keeping the exact-match snippet.
5. **Render.** Unified hit shape; budget-driven page; `Displaying` metadata plus a leading continuation note when more hits remain.

**Hit ceiling.** The fused list is capped at 200 hits; when the cap is reached the output shows `200+` and logs `scan_truncated`. The grep arm additionally has a scan budget (2,000 files / 50 MB) after which it stops and reports `scan: partial`.

**Scope pushdown.** A `path=` constraint is pushed into the ranked query itself (`source_path` exact-or-prefix match in SQL), so out-of-scope rows neither appear in file-scoped searches nor consume the hit budget ahead of in-scope rows. The `include` glob is likewise pushed into the ranked query as a loose-but-safe file-name `LIKE` constraint (simple `*`/`?` globs only) and is applied during the exact-arm scan itself; depth (`recursive`) and exact glob semantics are then enforced per arm *before* fusion, so out-of-filter hits can consume neither arm's scan/FTS budget nor the fused hit ceiling. The continuation command quotes every argument value, so paths with spaces survive copy-through.

#### 7.5.10 Tool contract — `files_search`

| Arg | Required | Meaning |
|---|---|---|
| `query` | yes | Search terms; quote a phrase to require it, commas separate alternatives |
| `path` | no | Workspace path scope (subtree or file) |
| `scope` | no | `workspace` (default) \| `stored` |
| `ref` | no | Stored entry to drill into, e.g. `$scratch/__result_3__`; implies `scope=stored` |
| `limit` | no | Hit cap per page (default 8) |
| `cursor` | no | Paging offset (default 0) |
| `mode` | no | `hybrid` (default) \| `exact` \| `ranked` — advanced escape hatch, visible to the model |
| `regex` | no | Treat `query` as a raw regex for the exact arm (advanced) |
| `recursive` | no | Descend into subdirectories of `path` (default `true`) |
| `include` | no | Glob matched against file names, e.g. `*.md` (default: none) |

Validation matrix:

| `scope` | `ref` | `path` | Behavior |
|---|---|---|---|
| omitted | — | — | Whole workspace corpus |
| workspace | — | given | Restrict to subtree/file (alias-resolved) |
| workspace | — | `$scratch/…` | Error + hint: use `scope=stored` or `ref=` |
| workspace | given | — | Error: `ref` implies stored scope |
| omitted | given | — | Scope inferred `stored`, single entry |
| stored | given | — | That one stored entry |
| stored | — | — | All stored entries for this session |
| stored | — | given | Error: use `ref=` for stored entries |
| stored | given | given | Error: mutually exclusive |

Output — one shape for both arms; a grep hit is an exact-match snippet with score 1.0, so the renderer never branches on mode:

```
$ files_search query="revenue growth slowing" path=reports/
ok
─ Displaying: 2 of 7
─ cursor: 0
─ scope: workspace
─ mode: hybrid
─────
5 more lower-relevance matches — page further only if the hits below are insufficient: files_search query="revenue growth slowing" path=reports/ cursor=2

[1] reports/q3-financials.md  lines 118-124  score 0.049  (exact+ranked)
    …APAC revenue growth slowing to 6%…
[2] reports/q2-financials.md  lines 44-88  score 0.016  (ranked)
    …we expect the pace of expansion to moderate…
```

For hits in a fresh vision-converted `<stem>.md` sibling with canonical page
markers, the header names the original document rather than the Markdown file
and inserts page provenance before the line range — for example
`[1] reports/q3.pdf  page 12  lines 118-124  score 0.049  (exact+ranked)`;
a cross-boundary hit uses `pages N-M`. Raw document text-layer hits, legacy
separator-only conversions, ambiguous source names, and scratch entries carry
no page attribution rather than a fabricated one.

Hits are best-first, so further pages are strictly less relevant in the ranked
arms; the continuation note says so because the productive next step is usually
reading the file region around the best hit rather than paging. In `mode=exact`
the ordering is positional rather than ranked, so the note keeps the plainer
`N more matches — for more entries, use:` form and paging is legitimate.

An `index` metadata line appears when the refresh pass was budget-truncated
(`index: partial · indexed: N · pending: M`).

```
$ files_search query="APAC revenue" scope=stored
ok
─ Displaying: 1 of 2
─ cursor: 0
─ scope: stored
─ mode: hybrid
─────
1 more lower-relevance matches — page further only if the hits below are insufficient: files_search query="APAC revenue" scope=stored cursor=1

[1] $scratch/__result_3__  lines 88-110  score 0.032
    …APAC segment commentary: revenue mix shifted…
```

- `Displaying: N of M` — N = hits actually rendered, M = fused list size (capped, `200+` when truncated).
- Paging is model-driven; `cursor` is a stateless offset. Offsets can drift if new content is indexed between pages — documented and accepted; a score-token cursor is the upgrade path if it ever matters.
- `scope=stored` with an empty corpus returns `ok`, `Displaying: 0 of 0`, and a hint to read/search files first. An evicted ref behaves the same way.
- Scores are **not comparable across scopes, refs, or corpora** — BM25 normalizes within the searched set. The score orders a result set; it is not a confidence measure. Stated in the tool docs.
- If a page's body would exceed `BODY_BUDGET_CHARS`, the full list is stored in the scratchpad as a computed entry and the top hits plus the ref are returned. Only this overflow case stores search results — routine pages are not persisted.

**`resolveRefs` guard.** `VirtualShell.resolveRefs` substitutes any argument value starting with `$scratch/` with the stored content. `files_search`'s `ref` and `path` arguments must be exempt (they consume the *reference*, not the content). This is an explicit allowlist in the substitution pass.

#### 7.5.11 Lifecycle and durability

- **Pad/index lockstep:** eviction purges index rows for the evicted entry, so `scope=stored` never returns content without a live ref.
- **Session delete** purges all stored rows for the session.
- **Run end** purges computed-key rows (`__result_N__`); file-backed stored rows persist.
- **Restart:** workspace rows and file-backed stored rows persist; the in-memory pad is empty, so the exact arm over stored content returns nothing while the ranked arm still works. Ref hydration: an unresolved `$scratch/<path>` whose path exists in the workspace is re-read from disk, re-stored (re-indexing only if changed), and resolved — no DB text copy needed.
- **True LRU:** `SessionScratchpad` eviction refreshes entry position on `get`/re-put; `MAX_ENTRIES` stays 20. Earlier behavior was insertion-ordered (the doc previously called it LRU).

#### 7.5.12 Degradation

| Condition | Behavior |
|---|---|
| Index unavailable / FTS5 probe failed | Grep-only, same output shape, `mode: exact` in metadata |
| File unindexable (binary, over cap, read error) | Zero-chunk marker row keyed by `(mtime, size)`; skipped cheaply on later passes instead of retried forever |
| Budget exhausted | `index: partial · indexed: N · pending: M`; stale-first ordering converges |
| `scope=stored`, empty corpus | `Displaying: 0 of 0` + hint |
| Legacy `mode=exact` output shape | Not retained — one renderer only; a regression is reverted in git rather than carried as a second contract |

**Known constraint:** `AgentLoop` polls `cancelFlag` between tool calls, not inside them, so a refresh cannot be interrupted. The 2–3 s budget keeps the worst case a nuisance rather than a bug; the future fix is to thread a cancellation probe into `ExecutionContext`.

#### 7.5.13 Out of scope — semantic retrieval (Phase B2)

Embeddings over the same chunk corpus via a configurable OpenAI-compatible endpoint (nomic-embed-text on the eval box is the candidate; benchmark against EmbeddingGemma 2 before choosing). Vectors as float32 blobs with brute-force cosine in Scala — no `sqlite-vec` dependency at document scale. Fused as a third RRF arm and exposed as a **separate semantic tool**, not a `files_search` mode, preserving the lexical/semantic split.

#### 7.5.14 Tests and evaluation

- **Unit:** chunker (overlap, blank-line preference, short content); FTS5 probe; filters; refresh (skip-unchanged, replace-on-change, purge-missing); supersede rule + alias; true-LRU eviction; run-end/session-delete purges; ref hydration.
- **Tool:** validation matrix; AND→OR fallback; fusion ordering (both arms > single arm); overlap merge; budget paging, `Displaying` metadata, and the leading continuation note (qualified in ranked modes, plain in exact); `200+` ceiling; stored-scope session isolation; `ref=` drill-down; empty/evicted hints; degradation; `resolveRefs` guard.
- **Benchmark (recorded):** on this machine — FTS5 insert ~3–4 MB/s (6.8 MB / 1,700 chunks in ~1.6–2.2 s); a top-10 BM25 query over that corpus in 67–182 ms including a fresh SQLite connection (pooled in production); PDFBox text extraction ~150–200 ms/page (a 2-page fixture takes ~0.3–0.5 s warm, independent of `sortByPosition`). A 50-page PDF therefore costs ~8–10 s of extraction, so a PDF-heavy workspace converges over several searches rather than one pass. Mitigation shipped: the refresh orders cheap text files before raw documents (stale-first within each class) and reports `index: partial` so the model can narrow with `path=`. Reproduce with `agentica.misctests.SearchBenchmark`.
- **Evaluation:** doc-eval before/after on the QAT Gemma retrieval config; compare tool-call counts and `llmUsage` (AG-42) per sweep; the success metric is fewer iterations and fewer futile retries, not just answer quality.

### 7.6 Agent Skills

Skills are spec-compliant `SKILL.md` directories discovered from two ordered sources: user-installed skills under `<AppDirs.dataDir>/skills` and bundled classpath resources listed by `skills/index.txt`. User skills take precedence by name. Only the skill name and description are included in the system prompt through `{{SKILL_INDEX}}`. When a task matches a description, the model calls `skills_read`, which returns the skill body as a normal tool observation; the existing plan→act→observe loop then follows those instructions using ordinary tools.

Skills are not a second executor or nested agent loop. They cannot grant permissions, bypass system rules, or execute bundled scripts. `scripts/` and `assets/` are readable resources only. Invalid skills are logged and skipped without failing startup.

See `docs/skills.md` for the format, installation path, and trust model.

---

## 8. System Prompt Design

*Note: the template specification below documents the Phase 2 textual protocol (`run(command=...)`, `[TOOL RESULT]`, `<done>`). The shipped `system_prompt.txt` instructs native function calling instead — the `{{TOOL_INDEX}}`, `{{ROOT_PATH}}`, `{{TODAY}}` slot mechanism is unchanged. See §3.5 and the checked-in resource for the current text.*

The system prompt is the primary interface between the codebase and the model's behavior. It must be maintained as a **checked-in text template** (not hardcoded in `ContextManager`) so it can be evolved, diffed, and tested independently.

**Decision (Q-14): Hybrid — static template file with runtime substitution slots.**

File: `backend/src/main/resources/system_prompt.txt` (checked in, diffable, editable without recompilation).

Substitution slots applied at startup/session start:
- `{{TOOL_INDEX}}` → `CommandRegistry.helpIndex()` (auto-updated when tools are added)
- `{{ROOT_PATH}}` → `session.rootPath`
- `{{TODAY}}` → current date (ISO-8601)

Template structure:

```
[IDENTITY]
You are Agentica, a local AI assistant. You are working in workspace: {{ROOT_PATH}}.
Today is {{TODAY}}.

[TOOL USAGE]
To use a tool, emit exactly:
  run(command="family.verb arg1=val1 arg2=val2")

You may call multiple tools in one response. After each tool call you will
receive a [TOOL RESULT] message. When you have finished, end your response
with <done> on its own line.

[TOOL INDEX]
{{TOOL_INDEX}}

[RESPONSE ENVELOPE]
Tool results arrive as:
  $ family.verb arg=val
  ok  (or error: <code>)
  ─ metadata
  ─────
  body

If a file is too large for context it is stored as $scratch/<path>.
Use run(command="llm_summarize text=$scratch/<path>") or targeted
files_search / files_read with lines= to query it.

[SAFETY]
- Never access paths outside the workspace.
- Only registered run() commands work; no shell execution.
```

The template is loaded once at `BackendServer` startup into a `String`, substitution applied per-session for `ROOT_PATH` and per-run for `TODAY`. `TOOL_INDEX` is substituted once at startup (tools don't change at runtime).

### 8.1 Full Template Specification *(Phase 2 record — superseded, see §8 note above)*

The following is the intended content of `system_prompt.txt`. Substitution slots are marked `{{SLOT}}`.

```
[IDENTITY]
You are Agentica, a local-first AI assistant running on the user's machine.
You have access to the user's workspace and a set of tools to help complete tasks.
Workspace: {{ROOT_PATH}}
Today: {{TODAY}}

[TOOL USAGE]
To call a tool, emit exactly this pattern in your response:

  run(command="family.verb arg1=val1 arg2=val2")

Rules:
- You may emit multiple run() calls in a single response. They are dispatched
  in the order they appear.
- After each tool call you will receive a [TOOL RESULT] message. Read it
  before deciding the next action.
- Do NOT emit run() and <done> in the same response.
- When you have completed the task and are ready to give your final answer,
  write your answer and then end your response with:

    <done>

  on its own line. If you forget <done>, your response will still be accepted
  but it is preferred.
- If a tool returns an error, read the hint: and try: lines and adapt your
  approach. Do not retry the exact same call unchanged.
- Call run(command="help") to see all available tools.
  Call run(command="help files") to see all verbs for a family.
  Call run(command="help files_read") to see full arg schema and an example.

[TOOL INDEX]
{{TOOL_INDEX}}

[TOOL RESULT FORMAT]
Tool results are delivered as [TOOL RESULT] messages in this envelope:

  $ family.verb arg=val
  ok
  ─ metadata-key: value
  ─────
  body content

Or on error:

  $ family.verb arg=val
  error: <code>
  ─ hint: what went wrong
  ─ try: run(command="...")   ← a suggested corrective action

Error codes: not_found, permission_denied, invalid_args, path_escaped,
cancelled, internal_error.

[SCRATCHPAD]
Every tool result is stored automatically in the scratchpad. Small results
include their content inline and also a stored: ref:

  $ files_read path=src/config.py
  ok
  ─ size: 2.1 KB · lines: 67 · stored: $scratch/src/config.py
  ─────
  <content>

Large results return only the ref (content too large for context):

  $ files_read path=big_report.txt
  ok
  ─ size: 120 KB · lines: 4821 · stored: $scratch/data/big_report.txt
  ─ hint: content too large for context; use targeted tools to query it
  ─ try: run(command="files_search query=\"term\" path=big_report.txt")
  ─ try: run(command="files_read path=big_report.txt lines=1-50")
  ─ try: run(command="llm_summarize text=$scratch/data/big_report.txt")

Computed results (search matches, llm_* outputs) get a counter ref:

  ─ stored: $scratch/__result_1__

Rules for scratchpad refs:
- All $scratch/ refs are stable within this session.
- Pass any $scratch/ ref as the value of any tool argument that accepts text
  (e.g. text=, content=). The full content is substituted before the tool
  runs — it never appears in the conversation history.
- Re-reading the same file returns the same ref if the file has not changed.
- Use stored refs to chain tool outputs without repeating large text in
  argument values: run(command="llm_summarize text=$scratch/__result_1__")

[PERMISSIONS]
- Filesystem writes, document conversions, web_fetch domains/downloads, and
  memory_set writes may require user approval. If you receive
  permission_denied, the user has been notified; do not retry immediately.
- Never attempt to access files outside the workspace ({{ROOT_PATH}}).
  path_escaped errors mean the path left the workspace boundary.

[BEHAVIOUR GUIDELINES]
- Think step by step before issuing tool calls. State your plan briefly.
- Prefer targeted reads over reading whole large files:
    files_search before files_read
    files_read with lines= for a known range
- Use memory_set to preserve important facts across a long multi-step task.
- If you are unsure what files exist, use files_list or files_search first.
- When a task is complete, give a concise summary of what was done.
- Do not apologise for tool failures; adapt and try a different approach.
- Do not fabricate file contents or tool results; always use run() to read
  actual data.
```

---

## 9. Observability, Debugging, and Testing

### 9.1 Debug Log Viewer (UI)

**Departure from FTRD §15a:** The FTRD describes a "debug pane in the UI" inline with chat. That pane was removed from `index.html` in a prior cleanup; `debug.js` is currently dead code (its `document.getElementById('debug-log')` target is absent).

Phase 2 deliberately replaces the inline debug pane with a **"Open debug log" button** that opens a dedicated log viewer window. Rationale: a separable window is more useful for a developer-facing debug surface — it can go on a second monitor, supports live filtering across long sessions, and survives navigation of the main chat. The same SSE/log information is exposed; only the rendering surface changes.

#### Backend: `GET /log/stream` WebSocket endpoint

> **Implementation note:** Originally designed as an SSE endpoint. Upgraded to WebSocket (`@cask.websocket`, `WsHandler`/`WsActor`) to enable proper connection lifecycle events — in particular `Ws.ChannelClosed` / `Ws.Close` which allow the background polling thread to shut down cleanly when the browser tab closes. SSE does not expose these lifecycle hooks in the Cask framework.

- `TraceLogger` writes to both stdout and a rolling file at `AppDirs.dataDir/logs/agentica.log`.
- `GET /log/stream` (authenticated) tails the log file in real time:
  1. On connect (`Ws.Open`), replay the last 200 lines from `agentica.log`.
  2. Then stream new lines as they arrive via a background virtual thread reading with `RandomAccessFile` (poll every 100ms).
  3. Each line is sent as a WebSocket text frame with the raw log line as data.
  4. On `Ws.ChannelClosed` or `Ws.Close`, the background thread terminates cleanly.
- Global log (all sessions, all tool calls). Client-side filtering handles narrowing.

#### Frontend: log viewer

- A **"Debug log"** button in the main UI header calls `window.open('/log-viewer.html')`.
- `log-viewer.html` is a minimal static page served by the backend:
  - Connects to `GET /log/stream` as a `WebSocket` (not `EventSource`).
  - Shows a connection-status indicator (Connected / Reconnecting / Disconnected).
  - Reconnects automatically with back-off on unexpected disconnect.
  - Renders lines with level-based colouring: INFO (default), WARN (yellow), ERROR (red).
  - Auto-scrolls to bottom; **"Pause scroll"** toggle.
  - **Filter input**: client-side substring filter on log lines (type `traceId`, `files_read`, `sessionId`, etc.).
  - **"Clear display"** button (clears the viewer display only, not the file).
- The code in `log-viewer.js` targets only `log-viewer.html` DOM elements.

### 9.2 Structured Tracing

`TraceLogger` emits structured log lines to **both stdout and `agentica.log`**. Log line fields:
- `traceId`, `sessionId`, `iteration`, `tool`, `status`, `durationMs`
- For LLM calls: `llm_call_complete` with `model`, `kind` (`chat`/`vision`), `tool`, `detail`, token counts (`unknown` when unreported), and `latencyMs`; `parentTraceId` links sub-calls to the outer run trace.
- For permission events: `tool`, `path`, `decision`, `grantTTL`.
- For context truncation: `messagesDropped`, `budgetTokens`.
- For parse failures: `rawResponse` (first 200 chars), `parseError`.

### 9.3 `RunStore` and Tool Run Persistence

`RunStore` exists but its schema needs to align with Phase 2 tool events. Each `ToolRun` record should store:
- `runId`, `sessionId`, `traceId`, `iteration`
- `tool` (e.g., `"files_read"`), `input` (raw args as JSON), `output` (rendered response), `status`, `durationMs`

**Decision (Q-15):** Per-call persistence. Each tool run record is written to `RunStore` immediately after execution. Safer for crash recovery and debug replay. (See also §3.5 logging decision.)

### 9.5 Agent Turn Persistence and Step Rendering

To make intermediate agent reasoning and tool calls visible — both during a live run and on session reload — a structured persistence mechanism captures the full trajectory of each agent invocation.

#### Data model

```scala
case class AgentTurnStep(
    stepType:   String,   // "thinking" | "tool_call"
    iteration:  Int,
    content:    String,   // LLM response text (thinking steps only)
    command:    String,   // raw tool command (tool_call steps only)
    result:     String,   // rendered tool output (tool_call steps only)
    durationMs: Long      // wall-clock dispatch time (tool_call steps only)
) derives ReadWriter

case class AgentTurn(
    id:             String,
    sessionId:      String,
    userMsgId:      String,   // the user message that triggered this run
    assistantMsgId: String,   // the persisted assistant message (final answer)
    steps:          List[AgentTurnStep],
    traceId:        String,
    timestamp:      String    // ISO-8601 at run completion
) derives ReadWriter
```

#### Persistence (`AgentTurnStore`)

- New SQLite table `agent_turns`; `steps` stored as a JSON-serialised text column (upickle).
- `init()`, `insert(turn)`, `listForSession(sessionId)` — steps deserialised on read.
- Foreign key to `sessions(id)` with `ON DELETE CASCADE`.
- `AgentTurnStore` instantiated in `BackendServer`, passed to `AgentLoop` and `Routes`.

#### `AgentLoop` wiring

- `AgentLoop` gains an `agentTurnStore: AgentTurnStore` constructor parameter.
- A `ListBuffer[AgentTurnStep]` accumulates during the run:
  - After each LLM call: append a `thinking` step with the full response text and current iteration.
  - After each tool dispatch: append a `tool_call` step with command, shell response text, and wall-clock `durationMs`.
- On `Final`: construct `AgentTurn` and call `agentTurnStore.insert()`. Not called on `Cancelled`.

#### API

`GET /sessions/:id/agent-turns` — returns JSON array of `AgentTurn` objects for the session, ordered by timestamp ascending.

`POST /sessions/:id/title` — accepts `{ "title": "..." }`, updates the session display title, and returns the updated `Session`. The same store method is also used when a first-turn generated title is emitted through the `final` SSE event.
`POST /sessions/:id/restart` — accepts `{ "fromMessageId": "..." }`, deletes all messages, agent turns, tool runs, and token usage after the specified message, and returns 204 on success. This is used to restart a conversation from a specific user message.

#### Frontend: live run

`chat.js` handles SSE events to build a collapsible steps block above each assistant message bubble:
- `onIteration` → creates a new iteration row with an expand/collapse header.
- `onToken` → streams LLM text into the current iteration's `agent-thinking` div.
- `onToolStart` → appends a tool chip (command row) to the current iteration.
- `onToolResult` → fills in the chip's result panel.
- `onFinal` → moves the last iteration's thinking text into the final answer bubble and removes the now-empty iteration row; removes the steps block entirely if no tool calls were made. If the final payload includes `sessionTitle`, the sidebar and chat header are updated immediately.

#### Frontend: session title metadata

The chat header now shows:
- Session display title (clickable to open rename modal).
- Working folder, when present.
- Creation timestamp (`Created: ...`) below the folder line in the same metadata style.

The sidebar list shows the session display title only. A session can be renamed from the chat header or by double-clicking the sidebar row.

#### Frontend: message actions

Each message (user and assistant) has an actions bar below the bubble containing:
- **Copy icon**: Copies the message content to clipboard
  - User messages: plain text copy
  - Assistant messages: rich HTML copy (preserves formatting for Word docs, etc.)
- **Restart icon** (user messages only): Restarts conversation from that point
  - Shows confirmation dialog before proceeding
  - Calls `POST /sessions/:id/restart` with `fromMessageId`
  - Deletes all messages, agent turns, tool runs, and token usage after the selected message
  - Reloads conversation history after successful deletion
- **Token stats icon** (assistant messages only): Toggles an inline stats panel below the actions bar showing:
  - **Tokens In** — total `promptTokens` summed across all LLM calls in the turn
  - **Tokens Out** — total `completionTokens` summed across all LLM calls in the turn
  - **Total Time** — total `latencyMs` (in seconds) summed across all LLM calls in the turn
  - Stats are fetched from `GET /sessions/:id/token-usage`, grouped and summed by `traceId` (one turn can have multiple LLM calls)
  - On history reload: fetched in parallel with messages and agent turns
  - On live run: fetched asynchronously after `onFinal` fires; copy button appears immediately, chart button appears once the fetch resolves

The actions bar is always visible, right-aligned below each message bubble.

#### Frontend: history reload

`loadHistory()` fetches `/messages` and `/agent-turns` in parallel. It builds an `assistantMsgId → AgentTurn` lookup and passes the appropriate `stepsEl` (pre-rendered, collapsed) to `appendMessage()` for each assistant bubble.

### 9.4 Replay Test Scaffolding

Golden scenario format (per FTRD §15c):

```yaml
# scenarios/read-and-summarize.yaml
description: "Read a file and produce a summary"
workspace:
  - path: "data/report.txt"
    content: "..."
prompt: "Summarize the file data/report.txt"
expected_tool_calls:
  - "files_read path=data/report.txt"
  - "llm_summarize text=..."
success_criteria:
  final_answer_contains: ["summary", "report"]
```

The test runner:
1. Creates a temp workspace with the specified files.
2. Instantiates `AgentLoop` with a `MockLLMProvider` that replays pre-recorded responses.
3. Verifies tool calls match expected sequence.
4. Records metrics (tool calls, tokens, latency) to SQLite.

**Decision (Q-16): Hybrid mock strategy.**

- **Phase 2 (building)**: `ScriptedLLMProvider` — constructor takes `List[String]`, returns one string per `stream()` call in order. Fast to write, no files. Used for all new scenarios while the system prompt is still evolving.
- **Post system-prompt stabilisation**: `RecordingLLMProvider` wrapper captures real model responses to a YAML file. Recorded scenarios are replayed by `ReplayLLMProvider` and treated as regression tests — a replay mismatch signals an unintended prompt change.
- **Recording mechanism**: ~30 LOC wrapper around `LLMProvider` that writes each response to `scenarios/<name>.yaml` alongside the golden scenario spec. Re-recording is a deliberate act, not automatic.

Both providers implement `LLMProvider`; `AgentLoop` is unaware of which is in use.

---

## 10. Design Decisions — Summary

All design questions raised during planning have been resolved. The table below summarises each decision with cross-references to the relevant section.

New `AgentEvent` cases added in Phase 2:
```scala
enum AgentEvent:
  case IterationBoundary(iteration: Int)
  case ToolCallStart(tool: String, input: String)
  case ToolCallResult(tool: String, output: String, durationMs: Long)
  case PermissionRequired(requestId: String, tool: String, path: Option[String], options: List[String], targets: List[PermissionPromptTarget])  // new
  case Final(assistantMessageId: String, sessionTitle: Option[String])
  case Cancelled
  case AgentError(message: String)
```

| # | Question | Impact |
|---|---|---|
| ~~**Q-1**~~ | ~~How should the `cancelFlag: AtomicBoolean` be threaded into `AgentLoop`?~~ | **Decided**: add to `AgentEngine.run()` signature |
| ~~**Q-2**~~ | ~~Is `maxAgentLoopIterations` hardcoded, global setting, or per-session?~~ | **Decided**: global advanced `AppSettings` field, default 20, not exposed in Settings UI |
| ~~**Q-3/Q-4/Q-13**~~ | ~~Tool result injection and tool call format~~ | **Decided**: plain `assistant`/`user` turns; inline `run(command="...")` text; `ToolCallParser` extracts and logs all calls |
| ~~**Q-5**~~ | ~~Final answer: absence of `run()` sufficient, or require explicit marker?~~ | **Decided**: explicit `<done>` marker required; soft fallback (accept without marker, log warning) if absent |
| ~~**Q-6**~~ | ~~Token budget for a single tool result body?~~ | **Decided**: fixed constant in `Presentation.scala` — 8000 originally, **15,000 since Oct 2026** (§4.5); overflow → `SessionScratchpad` with path-keyed stable refs + staleness check + LRU eviction (max 20 entries, true LRU since AG-31) |
| ~~**Q-7**~~ | ~~`files_search`: grep-based or index-based?~~ | **Decided**: grep-based (`java.nio.file`, no subprocess); Unix-aligned args for both `files_search` (grep-style) and `files_list` (ls-style); index-based search deferred to Phase 5. **Superseded**: hybrid grep + FTS5 BM25 with RRF landed in Phase 6 (AG-31, §7.5) |
| ~~**Q-8**~~ | ~~`memory_*`: session-scoped only or global cross-session in Phase 2?~~ | **Decided**: session-scoped only; `MemoryStore` trait with `Option[sessionId]` ready for Phase 6 global upgrade |
| ~~**Q-9**~~ | ~~`llm_*` tools: same provider or configurable separate model?~~ | **Decided**: same `LLMProvider`; fresh isolated message list per tool call, no session context shared; token accounting via `TokenAccounting.record` with a dedicated `LLMCallKind` and the tool name |
| ~~**Q-10**~~ | ~~Permission prompts: SSE-based run suspension or natural language relay + re-submit?~~ | **Decided**: Option A — `PermissionRequired` SSE event; run suspends through `PermissionCoordinator` on a per-request `CompletableFuture`; UI modal with session-primary single-target buttons or independent per-target review controls; `POST /permissions/:runId` with `requestId`; 60s timeout → graceful `permission_denied` |
| ~~**Q-11**~~ | ~~Context budget: fixed constant, global setting, or model-derived?~~ | **Decided**: global `AppSettings` field `contextBudgetTokens` (default 8000); newest-first history inclusion; system prompt + current user msg + in-flight tool results always included |
| ~~**Q-12**~~ | ~~Is context summarization required for Phase 2 or deferred?~~ | **Decided**: deferred to Phase 5; silent truncation of oldest messages in Phase 2 |
| ~~**Q-13**~~ | ~~Duplicate of Q-3/Q-4~~ | **Decided**: see Q-3 |
| ~~**Q-14**~~ | ~~System prompt: file-based template or programmatically generated?~~ | **Decided**: hybrid — `system_prompt.txt` resource file with `{{TOOL_INDEX}}`, `{{ROOT_PATH}}`, `{{TODAY}}` substitution slots; `TOOL_INDEX` filled from `CommandRegistry` at startup |
| ~~**Q-15**~~ | ~~Tool run persistence: per-call or end-of-run batch?~~ | **Decided**: per-call (covered by Q-3 logging decision) |
| ~~**Q-16**~~ | ~~Mock LLM in tests: pre-recorded or scripted sequences?~~ | **Decided**: hybrid — `ScriptedLLMProvider` for new scenarios; `RecordingLLMProvider` + `ReplayLLMProvider` for regression lock-in once system prompt stabilises |
| **Q-17** | **Retrieval architecture (AG-31, Phase 6)** | **Decided**: FTS5 chunk index (one table, `workspace` + `stored` kinds) with hybrid grep + BM25 fused by RRF; `files_search` gains `scope`/`ref` and budget-driven paging (`Displaying: N of M`, `For more entries, use:`); no separate `scratch_search` tool; incremental refresh-on-search with a 2–3 s budget; raw-doc text-layer indexing with VLM conversion on demand and a supersede rule; semantic retrieval deferred to a separate tool. See §7.5. |

---

## 11. Implementation Order (Suggested)

Given the dependency graph, the recommended order is:

1. `CommandAst` + `Tokenizer` (no dependencies; unit-testable immediately)
2. `Tool` trait + `PathSandbox` utility
3. `SessionScratchpad` (no tool dependencies; needed by presentation layer)
4. `files_*` tool implementations (execution layer only, no presentation)
5. `CommandRegistry` + `VirtualShell` stub dispatch
6. `Presentation` layer + `AgentResponse` (uses `SessionScratchpad` for overflow routing)
7. `memory_*` tool implementations + `MemoryStore` DB schema
8. `ScopeStore` + path sandbox integration
9. `ContextManager` Phase 2 (token-budget-aware window)
10. `AgentLoop` Phase 2 (full iteration loop)
11. `llm_*` tool implementations (depend on `LLMProvider.complete`; accept `$scratch` refs)
12. System prompt finalization (depends on `CommandRegistry.helpIndex`)
13. Log file output for `TraceLogger` + `GET /log/stream` endpoint + `log-viewer.html` + "Debug log" button
14. Replay test scaffolding (`ScriptedLLMProvider` first) + first 5 golden scenarios

---

## 12. Files Modified / Created in Phase 2

### New implementations (replacing stubs):
- `shell/CommandAst.scala`
- `shell/Tokenizer.scala`
- `shell/CommandRegistry.scala`
- `shell/VirtualShell.scala`
- `shell/Presentation.scala`
- `tools/Tool.scala`
- `tools/files/FilesRead.scala`, `FilesWrite.scala`, `FilesList.scala`, `FilesSearch.scala`, `FilesStat.scala` — **`FilesRead` and `FilesSearch` always store results in `SessionScratchpad` and return a `stored:` ref (§4.7)**
- `tools/memory/MemoryGet.scala`, `MemorySet.scala`, `MemoryList.scala`
- `tools/memory/MemoryStore.scala` *(new)*
- `tools/llm/LlmSummarize.scala`, `LlmExtract.scala`, `LlmClassify.scala`
- `permissions/ScopeStore.scala`
- `agent/AgentLoop.scala` *(full replacement of Phase 1 stub)*
- `agent/ContextManager.scala` *(extended)*

### Modified:
- `session/Models.scala` — add `MemoryEntry`, extend `ToolRun` fields; **add `AgentTurnStep` and `AgentTurn` case classes** (Phase 2.5)
- `BackendServer.scala` — wire `CommandRegistry`, `VirtualShell`, new `AgentLoop` constructor; load `system_prompt.txt`; add `scratchpads: TrieMap[sessionId, SessionScratchpad]`; clean up on session delete; **instantiate and init `AgentTurnStore`** (Phase 2.5)
- `server/Routes.scala` — add `cancelFlag` to `agentEngine.run()` call; add the `PermissionCoordinator` `TrieMap[(runId, requestId), CompletableFuture[GrantDecision]]` registry; add `POST /permissions/:runId`; **upgrade `GET /log/stream` to WebSocket (`@cask.websocket`, `WsHandler`/`WsActor`)** (Phase 2); **add `GET /sessions/:id/agent-turns`** (Phase 2.5); serve `log-viewer.html` static route
- `agent/AgentEngine.scala` — add `cancelFlag: AtomicBoolean` parameter to `run()`; add `PermissionRequired` to `AgentEvent` enum
- `agent/AgentLoop.scala` — **add `agentTurnStore: AgentTurnStore` constructor parameter; accumulate `thinking`/`tool_call` steps in `ListBuffer`; persist `AgentTurn` on `Final`** (Phase 2.5)
- `settings/SettingsStore.scala` — add `maxAgentLoopIterations: Int = 20` and `contextBudgetTokens: Int = 8000` to `AppSettings`
- `observability/TraceLogger.scala` — add file output to `AppDirs.dataDir/logs/agentica.log` alongside stdout; expand structured field set
- `ui/index.html` — add "Debug log" button; add permission modal
- `ui/js/chat.js` — handle `permission_required` SSE event, show modal, POST decision; **Markdown rendering via `marked.js`; live step rendering via `onIteration`/`onToolStart`/`onToolResult`; `loadHistory` with agent-turn interleaving** (Phase 2 / 2.5)
- `ui/js/settings.js` — omit `maxAgentLoopIterations` and `contextBudgetTokens` from the settings modal; backend patch semantics preserve these advanced settings on save
- `ui/css/main.css` — **add agent step styles (`.agent-steps`, `.agent-iter`, `.agent-thinking`, `.agent-tool-chip`)** (Phase 2.5)

### New resources:
- `backend/src/main/resources/system_prompt.txt` — hybrid template with `{{TOOL_INDEX}}`, `{{ROOT_PATH}}`, `{{TODAY}}` slots; **`[SCRATCHPAD]` section updated to reflect auto-store design — all results carry a `stored:` ref; no `[CHAINING]` section (§4.7)**
- `ui/log-viewer.html` — dedicated log viewer page (opens via `window.open`)
- `ui/js/log-viewer.js` — connects to `GET /log/stream` via **WebSocket**, renders/filters log lines, shows connection status, auto-reconnects
- `ui/js/marked.min.js` — self-hosted Markdown renderer (JavaFX WebView compatible)
- `agent-replays/*.json` — golden scenario response scripts

### New persistence layer (Phase 2.5):
- `session/AgentTurnStore.scala` — `init()`, `insert()`, `listForSession()`; steps as JSON column

### New utility:
- `shell/PathSandbox.scala` *(shared path resolution + escape check)*
- `shell/ToolCallParser.scala` *(extracts `run()` calls from model output)*
- `shell/SessionScratchpad.scala` *(session-scoped content cache: `ScratchEntry`, `SessionScratchpad`)*
- `agent/ExecutionContext.scala` *(carries rootPath, traceId, sessionId, scopeStore, scratchpad)*
- `permissions/Models.scala` *(`Grant`, `GrantTTL`, `GrantDecision`)*

### New test scaffolding:
- `tests/.../ScriptedLLMProvider.scala` *(takes `List[String]`, returns one per `stream()` call)*
- `tests/.../RecordingLLMProvider.scala` *(wraps real provider, writes responses to YAML)*
- `tests/.../ReplayLLMProvider.scala` *(reads YAML, replays; mismatch fails)*
- `tests/.../GoldenScenarioRunner.scala` *(temp workspace + agent loop + assertions)*
- `tests/.../AgentTurnStoreTest.scala` *(7 tests: init, insert, round-trip, session scoping, ordering, fields, unicode)* (Phase 2.5)
- `tests/.../AgentLoopTest.scala` — **trajectory tests added** (6 tests: single-shot, tool call, multi-tool, multi-iteration, result fidelity, cancelled run) (Phase 2.5)

---

## 13. Tool Ecosystem (Phase 3+)

This section maps the full set of planned tools for Agentica, grouped by category. Tools marked **Phase 3** are implemented using pure-JVM dependencies. Tools marked **Phase 4** require external binaries or cloud APIs.

### 13.0 Reference Use Cases

The following use cases drive tool design and are referenced throughout this section:

| ID | Use Case | Triggering Input | Desired Output | Key Tools Needed |
|---|---|---|---|---|
| **UC1** | **Web to Presentation** | URLs or PDFs containing research/articles | PPTX slide deck summarizing content | `browser_open`, `files_read_pdf_to_markdown`, `llm_summarize`, `files_write_pptx` |
| **UC2** | **Image to Document** | Image file (diagram, whiteboard, screenshot) | DOCX or PDF describing the image content | `vision_describe`, `files_write_docx` |
| **UC3** | **Audio to Presentation** | Audio file (meeting recording, podcast) | PPTX with transcript summary and key points | `audio_transcribe`, `llm_summarize`, `files_write_pptx` |

### 13.1 Browser Tools (`browser_*`)

**Goal:** Full web content extraction and automation using headless browsers.

**Libraries:** `playwright-java` (Microsoft Playwright Java bindings) — requires `chromium`/`firefox` browser binaries via `playwright install`.

| Tool | Args | Output | Phase |
|---|---|---|---|
| `browser_open` | `url` | Page text/markdown | Phase 3 |
| `browser_select` | `selector` (CSS), `attribute` (optional) | Selected element text | Phase 3 |
| `browser_click` | `selector` | Confirmation + new page state | Phase 4 |
| `browser_fill` | `selector`, `value` | Confirmation | Phase 4 |
| `browser_screenshot` | `url` or `selector`, `fullPage` | PNG bytes (stored to scratchpad) | Phase 4 |
| `browser_pdf` | `url` | PDF bytes (stored to scratchpad) | Phase 4 |

**Use cases:**
- **UC1 (web→PPTX):** `browser_open` + `browser_select` to extract content from JS-rendered pages
- **UC2 (image review):** `browser_screenshot` for visual verification of pages

### 13.2 Document Tools (`files_read_*`, `files_write_*`)

**Goal:** Read and write Office documents. Two approaches: **Markdown-first** (recommended for LLM generation) and **Direct API** (fallback).

**Libraries:**
- **Pandoc** (external) — converts Markdown to DOCX/PPTX with template support
- **Flexmark** (JVM) — parses Markdown AST for custom rendering
- **Apache POI** (JVM) — direct DOCX/PPTX construction (fallback)
- **Apache PDFBox** (JVM) — direct PDF generation
- **Playwright** (external, already required for `browser_*`) — HTML → PDF

#### Markdown-First Approach (Recommended)

The agent generates documents in Markdown format first, then converts:

```
Content → Markdown → [Pandoc] → DOCX/PPTX
         ↓
         → [Flexmark → POI] → DOCX/PPTX (fallback)
         ↓
         → [Playwright] → PDF (print-to-PDF)
```

**Benefits:**
- **LLM-friendly** — Markdown is simpler to generate than HTML or API calls
- **Human-verifiable** — User can preview `.md` before conversion
- **Professional output** — Pandoc templates provide consistent branding
- **Graceful degradation** — Pure-JVM fallback if Pandoc unavailable

| Tool | Args | Output | Phase |
|---|---|---|---|
| `files_write_markdown` | `path`, `content` | Saved `.md` file | Phase 3 |
| `files_markdown_to_docx` | `path`, `template` (optional) | DOCX file | Phase 3 |
| `files_markdown_to_pptx` | `path`, `template` (optional) | PPTX file | Phase 3 |
| `files_markdown_to_pdf` | `path` | PDF file | Phase 3 |
| `files_read_pdf_to_markdown` | `path`, `enrich_images` (default true) | Path to cached `<doc>.md` | Phase 3 (done) |
| `files_read_docx_to_markdown` | `path`, `enrich_images` (default true) | Path to cached `<doc>.md` | Phase 3 (done) |
| `files_read_pptx_to_markdown` | `path`, `enrich_images` (default true) | Path to cached `<doc>.md` | Phase 3 (done) |

**Markdown slide format for PPTX:**
```markdown
---
title: Q3 2024 Results
---

# Revenue Overview

- $42M (+23% YoY)
- Strong enterprise adoption

---

# Key Drivers

1. Seat expansion: +15%
2. New logos: +8%
```

**Design notes:**
- All document tools respect `PathSandbox` checks (workspace-scoped paths only).
- `files_read_*` outputs plain text for LLM consumption; original file remains in workspace.
- Pandoc is an optional external dependency; graceful fallback to Flexmark + POI if unavailable.
- Templates (`.docx`, `.pptx`) can be stored in workspace for branded output.

**Use cases:**
- **UC1 (web→PPTX):** `browser_open` → `llm_summarize` → `files_write_markdown` → `files_markdown_to_pptx`
- **UC2 (image→DOCX):** `vision_describe` → `files_write_markdown` → `files_markdown_to_docx`
- **UC3 (audio→PPTX):** `audio_transcribe` → `llm_summarize` → `files_write_markdown` → `files_markdown_to_pptx`

### 13.3 Vision Tools (`vision_*`)

**Goal:** Extract structured descriptions from images.

**Implementation:** Uses multimodal LLM via `LLMProvider`. Not a JVM library — depends on the connected LLM supporting `image_url` in messages (GPT-4V, LLaVA, etc.).

| Tool | Args | Output | Phase |
|---|---|---|---|
| `vision_describe` | `path` (image file in workspace) | Structured description | Phase 4 |
| `vision_extract_text` | `path` | OCR text | Phase 4 (uses LLM or Tesseract) |

**Design notes:**
- Images must be in the workspace (PathSandbox check applies).
- Tool reads image bytes, base64-encodes, sends to LLM with prompt: *"Describe this image in detail..."*
- Output is plain text suitable for downstream `files_write_docx` or `memory_set`.

### 13.4 Audio Tools (`audio_*`)

**Goal:** Transcribe audio files to text.

**Implementation:** External dependency — no pure-JVM solution matches Whisper quality.

| Tool | Args | Output | Phase |
|---|---|---|---|
| `audio_transcribe` | `path`, `language` (optional) | Transcribed text | Phase 4 |

**Use case:**
- **UC3 (audio→PPTX):** `audio_transcribe` → `llm_summarize` → `files_write_pptx`

**Options:**
- **Option A (subprocess):** Call `whisper` CLI if installed on host. Graceful degradation if missing.
- **Option B (cloud API):** POST to OpenAI `/v1/audio/transcriptions` or Azure Speech. Requires API key.
- **Option C (bundled binary):** Package `whisper.cpp` per-platform (complex; deferred).

**Recommendation:** Implement Option A first (subprocess with detection), add cloud fallback later.

### 13.5 Web Search and Web Fetch

`web_search`, `web_fetch`, and browser automation solve different problems. Search is a fast discovery primitive: it returns ranked titles, URLs, and snippets. Fetch is a bounded static-page reader for the search-then-fetch workflow. Browser tools are page-reading and interaction primitives: they load a page, render JavaScript, extract content, and operate on elements. None replaces the others.

#### `web_search` — implemented (AG-71)

| Tool | Args | Output | Status |
|---|---|---|---|
| `web_search` | `query` (required, at least two distinct terms, maximum 500 characters), `max_results` (optional, default 5, clamp 1–10), `domain` (optional hostname restriction) | Numbered Markdown results plus structured JSON in the scratchpad | Implemented |

The implementation uses one `SearchEngine` abstraction. Engines differ by `SearchAccess` rather than by separate engine/provider types:

- **Keyless engines:** Bing RSS, DuckDuckGo Lite, Mojeek, Wikipedia. When no API key is configured, they are queried in parallel and their ranked lists are fused with reciprocal-rank fusion.
- **Keyed engines:** Brave, Tavily, You.com, SerpApi. `webSearchProvider=auto` tries configured keys in Brave → Tavily → You.com → SerpApi order. An explicit provider is attempted first, then the remaining configured keyed engines follow in automatic order. SerpApi uses the Google Light engine through `GET https://serpapi.com/search`; because its `num` parameter is no longer reliable, result-count limiting remains client-side.
- **Fallback:** an actual runtime failure of a keyed engine tries the next configured keyed engine. Only after all keyed engines fail does the coordinator enter keyless fan-out. A successful empty result set stops the cascade; result count is not treated as a quality signal. Missing or blank keys do not count as runtime failures; they simply make that keyed engine unavailable.
- **Resilience:** per-engine timeouts, error classification, and process-wide circuit breakers absorb individual engine failures. A successful empty response is not a failure and does not trip a circuit.
- **Parser drift:** keyless HTML parsers distinguish extracted results, explicit no-results markers, and challenge pages. A page with neither recognizable results nor a recognized no-results marker is `Malformed` rather than an honest empty result set, so layout drift trips the circuit instead of silently degrading the engine to zero results.
- **Input validation:** queries must contain at least two distinct alphanumeric terms (case-insensitive; punctuation separates terms) and may not exceed 500 characters. This rejects bare one-word searches without imposing a large character floor.
- **Domain restriction:** `domain` is normalized to an ASCII hostname. A `site:` term in the query is also recognized. Providers that support a native hard filter use it (Tavily `include_domains`); others receive a `site:` query. Results are filtered again by host so a provider cannot silently return off-domain hits. Wikipedia is skipped for domain-restricted searches.
- **Canonicalization:** result URLs are validated as HTTP(S), normalized, stripped of fragments/tracking parameters, and deduplicated before fusion.
- **Scratchpad:** structured diagnostics/results are stored under hash-derived run-scoped `web_search_<sha256>.json` keys and exposed as `$scratch/...` references. API keys and authorization headers are never stored or logged.
- **Privacy:** queries are sent to remote search engines. The settings UI and system prompt disclose this; Phase 1 intentionally has no permission gate.
- **Settings:** `webSearchProvider` plus `braveAPIKey`, `tavilyAPIKey`, `youAPIKey`, and `serpAPIKey`; resolution is environment (`BRAVE_API_KEY`, `TAVILY_API_KEY`, `YDC_API_KEY` or `YOU_API_KEY`, `SERPAPI_KEY` or `SERPAPI_API_KEY`) → OS keychain → settings fallback. `webFetchPDFTextFallback` defaults to true. `webTrustedDomains` is a user-global list; `webTrustPopularDomains` defaults to true and uses the embedded Tranco seed. The settings tab offers an authenticated non-persisting test action. Validation is strict about intent: a configured keyed engine is probed without keyless fallback, an explicit provider missing its key is a configuration error, and keyless fan-out is probed only for keyless-only configuration.
- **Runtime wiring:** `AgentLoop` converts the per-run `AppSettings` snapshot into immutable `ToolRuntimeSettings`; web-search configuration lives in its `webSearch` section so future feature configuration does not expand `ExecutionContext` with more top-level arguments.

Implementation deltas from the original ticket draft: no `HttpTransport` wrapper (engines call `requests-scala` directly), `scala-scraper` 3.3.0 for HTML parsing, no `preferKeyed` setting (presence of a key means keyed-first), one unified `SearchEngine` trait, You.com is keyed-only in this first cut, and browser internals are intentionally absent until the separate `browser_*` work. Future browser implementation files belong under `agentica.web.browser`; future web/browser tool adapters belong under `agentica.tools.web`.

#### `web_fetch` — implemented

| Tool | Args | Output | Status |
|---|---|---|---|
| `web_fetch` | `url` (required, public HTTP/HTTPS), `max_chars` (optional, default 20,000, clamp 1,000–100,000) | Readable text plus metadata and a scratchpad reference | Implemented |

`web_fetch` is the static-page reader for the search-then-fetch workflow. It complements rather than replaces `browser_open`; JavaScript-rendered SPAs still require a browser tool.

- **Supported content:** HTML/XHTML, plain text, JSON, XML, PDF, DOCX, and PPTX. Remote documents use the shared `DocumentIngestion` pipeline rather than a separate text-only PDF path.
- **Domain approval:** every fetch requires a first-seen-domain grant keyed by exact scheme and host, e.g. `https://example.com/`, unless the host is user-trusted, in the embedded Tranco top 10,000, explicitly named in a user message in the session, or the session has research mode on. `www.` is folded into the key. Cross-scheme and cross-host redirects are rejected rather than inheriting that grant.
- **Exfiltration friction:** path and query values are checked for long opaque tokens and distinctive workspace text. Suspicious URLs add a separate deny-by-default approval target whose warning shows only the host and reason; the complete URL remains inspectable behind the collapsed disclosure.
- **User workspace documents:** when a user-selected workspace exists and the URL names a supported document, the source is written to `<workspace>/downloads/<filename>` behind a `downloads` permission grant in addition to the domain grant. If both are missing, one review card asks for both with independent radio decisions. The converted Markdown sibling is written beside it.
- **Temporary session workspace:** folderless sessions receive an Agentica-owned workspace under `AppDirs.stateDir/ephemeral-workspaces/<session-id>/`. Its `downloads/` directory is created lazily on the first persisted document. Recognized and extensionless document URLs persist there without a permission prompt, so later turns and `files_read` can reuse the source and `.md` sibling.
- **True fallback:** when no workspace exists at all, conversion happens in a temporary directory and the files are deleted after the annotated content is returned.
- **Provider degradation:** configured VLM if it supports vision → primary LLM if it supports vision → PDFBox text extraction for PDF when `webFetchPDFTextFallback` is enabled → structured error. DOCX/PPTX fail cleanly without a vision-capable provider.
- **Text-layer fallback:** PDFBox extracts page by page and preserves canonical `<!-- page N -->` markers. Metadata records `conversion: text-layer`; empty pages become `[Page N: no text layer]`. Page citations remain valid, with lower transcription fidelity than Vision-First.
- **Citations:** remote document output exposes `citation_source`, `[Page N]` anchors, and `cite_as` using the cached filename, e.g. `(downloads/report.pdf, page 8)` or `(report.pdf, page 8)` for ephemeral files. `AgentLoop` records `web_fetch` page evidence in the same ledger as `files_read` and `files_search`.
- **Large content:** the full annotated Markdown is stored in the scratchpad and an inline preview is returned. Pages beyond the preview are not citable until AG-75 adds scratch-range reading.
- **HTML extraction:** Jsoup removes scripts, styles, navigation, forms, and other boilerplate, then renders headings, paragraphs, lists, blockquotes, and tables as compact Markdown-like text. Hidden inline elements and Unicode format characters are removed before rendering.
- **Remote-document provenance:** converted remote Markdown keeps canonical page markers and a hidden `.provenance.json` sidecar marks it as web-derived; `files_read` and `files_search` surface that as untrusted metadata.
- **Bounds:** 3 redirects, 2 MiB response cap, 8 s read timeout, and a 20,000-character default inline limit. The full extracted text is always stored in the scratchpad.
- **SSRF protection:** only HTTP/HTTPS is allowed; embedded credentials are rejected; parser-agreement canonicalization rejects ambiguous hosts and resolver-dependent numeric forms before DNS; loopback, private, CGNAT, link-local, benchmarking, documentation, multicast, reserved, unique-local IPv6, and metadata-service addresses are blocked, including IPv4-mapped, NAT64, 6to4, and IPv4-compatible IPv6 forms. Every redirect destination is validated again.
- **SSRF accepted risks:** DNS pinning is intentionally not implemented because the JVM HTTP stack resolves internally; if system proxy properties are ever honored, the local-IP check is advisory because the proxy resolves the target.
- **SSRF parser notes:** IDNA encoding parity is not separately modeled because Java does not perform UTS-46 hostname encoding; non-ASCII hosts are rejected or passed raw by the JVM parsers.
- **Prompt injection:** fetched content is marked as untrusted data, hidden/Unicode-smuggling payloads are stripped where possible, first-seen domains and suspicious outbound URLs require approval, and `memory_set` writes are gated per key. These are risk-reduction measures, not a guarantee that the model will ignore embedded instructions.
- **Failure behavior:** non-2xx responses, unsupported content types, oversized bodies, DNS failures, conversion failures, and extraction errors return a structured tool error rather than partial fabricated content.

#### Web content trust model (AG-78 Layers 1 and 2)

- `UntrustedContent.mark` prefixes web-derived text with a stable provenance marker and adds `untrusted: true` metadata.
- `web_fetch` and `web_search` store scratch entries with `ScratchProvenance.UntrustedWeb`.
- `CompressionMiddleware` re-marks compressed previews from untrusted scratch entries.
- `FilesSearch` marks stored-scope hits from untrusted entries and workspace hits whose converted Markdown has a provenance sidecar.
- `ScratchHydration` preserves untrusted provenance when rehydrating file-backed refs.
- Remote documents keep canonical page markers in the `.md` file and write a hidden sidecar:

```text
downloads/report.md
downloads/.report.md.provenance.json
```

The sidecar contains `untrusted` and `sourceUrl`. It is hidden by filename only; the `downloads/` directory remains normal. Workspace indexing and exact search skip hidden segments, so the sidecar is metadata, not searchable content.

Layer 2 adds outbound and persistence friction on top of provenance:

- `web_fetch` requires an exact scheme/host domain grant; the grant is scoped to that key even when the client omits `pathPrefix`.
- `www.` is folded into the host key. User-configured trusted domains cover subdomains; the embedded Tranco top-10,000 seed matches exact hosts only.
- Domains explicitly named in any user message in the session are trusted for that session.
- A domain plus `downloads` requirement is one review card with independent per-target radio decisions; Cancel denies all targets.
- Per-session research mode skips domain prompts but keeps suspicious-URL and document-download approval; enabling it requires an explicit confirmation warning.
- Cross-scheme or cross-host redirects fail with a structured error instead of reusing the original domain grant.
- Suspicious path or query values add a separate approval target; the warning shows the host and reason, not the suspected value, while the complete URL remains inspectable behind the collapsed disclosure.
- `memory_set` requires a per-key grant, so an injected write cannot silently persist across sessions or reuse another key's approval.

---

## 14. Out of Scope for Phase 2

Noted explicitly to avoid scope creep:

- **Progress events** for long-running tools (`─ progress: N% · ...` per FTRD §10 envelope spec) — no Phase 2 tool is long-running.
- **`$last`/`$1`/`$2` general-purpose output-capture variables** (FTRD §10) — automatic scratchpad storage (§4.7) covers the primary chaining use case: every result already carries a `$scratch/` ref. General-purpose named capture slots remain deferred.
- **`commit()` tool** (FTRD §10) — sensitive operations remain guarded by their existing permission checks.
- **Cross-session memory** — `MemoryStore` trait is ready for it but Phase 6.
- **Context summarization on truncation** — Phase 5.
- **RAG / proactive file injection** — Phase 5; files enter context only via explicit `files_read` in Phase 2.
- **Cloud LLM provider routing** for `llm_*` tools — Phase 3+ once cloud providers exist.
- ~~**Native function-call message role**~~ — implemented as the sole model-facing tool transport; assistant calls and `role=tool` results are persisted with call IDs.
- **Office document tools** (`files_read_docx_to_markdown`, `files_write_pptx`, etc.) — Phase 3 (see §13.2).
- **Browser automation** (`browser_*`) — Phase 3–5 (see §13.1).
- **Vision tools** (`vision_*`) — Phase 4 (see §13.3).
- **Audio transcription** (`audio_*`) — Phase 4 (see §13.4).
- **Packaging** (`jlink`, `jpackage`) — Phase 5.

---

## 15. History and Post-implementation Learnings

### Text protocol experiment

The Phase 2 implementation intentionally used a free-form `run(command="...")` envelope. That choice targeted the local-model ecosystem available at the time and retained a compact command index, progressive `help`, and a Unix-inspired execution/presentation split. The original design also deferred native function calling until cloud-provider integration.

The first comparative cloud evaluation in October 2026 exposed a transport-level confound. Local Qwen through LM Studio generally followed the prompt convention, while GLM-5.3 through Valar emitted several learned tool-call dialects: tagged command text, direct `files_*` calls, JSON calls naming individual functions, and JSON calls wrapping the old `run` command. Shared and shuffled sessions amplified the mismatch as prior malformed output accumulated in context. Tool formatting failures then appeared as answer-quality or judge failures.

### Decision and retained design

Agentica now uses provider-native structured tool calls for both local and cloud providers, with one generated function per registered command and no production text fallback. The text grammar and `run` wrapper are not treated as a model ABI. The durable parts of the earlier design remain:

- canonical `family_verb` identifiers, with family and verb retained as structured metadata, and a single command registry;
- the `validate → execute → render` tool lifecycle;
- path sandboxing and permission coordination;
- scratchpad references and substitution;
- compact result envelopes, overflow handling, and error guidance;
- progressive discovery through the native `help` function.

The main learning is that command-layer semantics and model-facing transport are separate concerns. A compact, discoverable command architecture remains useful, but its transport should match the structured interface on which current models and serving stacks are trained. Evaluation harnesses must also distinguish protocol failures from answer-quality failures.

### Source reference

The surviving mirror of the original Manus backend-lead post is:

https://gist.github.com/thoroc/973bef1770387e1986876ab6c6d20947

The post motivates a compact command layer and execution/presentation separation; it does not require parsing tool calls from unrestricted assistant text.

---

*End of Phase 2 Technical Design.*
