# Agentica Task List

This task list tracks implementation work by phase. It reflects the current browser-first architecture: the Scala backend serves both the REST/SSE API and the static `ui/` files, while a JavaFX WebView thin launcher is planned as the packaged-mode path.

---

## Phase 1 — Browser MVP

Goal: provide a working local app that runs as a JVM backend plus browser UI.

### Completed

- [x] Serve `ui/` static files from the Scala backend.
- [x] Add browser entry URL: `http://localhost:<port>/?token=<token>`.
- [x] Remove runtime dependency on Tauri from the primary UI path.
- [x] Initialize frontend API client from `window.location.origin`.
- [x] Read bearer token from the `?token=` query parameter.
- [x] Protect API/SSE routes with bearer-token auth.
- [x] Support SQLite-backed sessions and messages.
- [x] Store SQLite DB under OS-standard app data directories.
- [x] Implement chat UI using vanilla HTML/CSS/JS.
- [x] Implement streaming responses over SSE/fetch streaming.
- [x] Add Phase 1 `AgentLoop` stub: single streaming LLM call, persistence, token accounting, final event.
- [x] Support LM Studio / OpenAI-compatible local LLM endpoint.
- [x] Keep Ollama provider available.
- [x] Add new-session modal with root-path text input.
- [x] Add browser folder picker fallback that can populate the selected folder name.
- [x] Add `launch.sh` for Linux/macOS browser mode.
- [x] Add `launch.bat` for Windows browser mode.
- [x] Configure Maven shade plugin for a runnable fat jar.
- [x] Update `README.md` for browser-first operation.
- [x] Update `docs/FTRD.md` for browser-first architecture.

### Remaining / Cleanup

- [x] Remove or update stale Tauri comments in source code.
- [x] Make backend bind host configurable via an environment variable such as `AGENTICA_HOST`. (Done in AG-40.)
- [x] Prefer `127.0.0.1` for packaged mode and allow `0.0.0.0` for WSL/browser development. (Done in AG-40 — `AGENTICA_HOST`, default `127.0.0.1`.)
- [x] Security: remove the hardcoded `"dev-token"` fallback in `Auth` — either fail closed when `AGENTICA_TOKEN` is unset, or generate a random per-launch token and print it to stdout. (Done in AG-40 — random per-launch token printed to stderr.)
- [x] Security: constrain `POST /sessions` `rootPath` — a caller can currently point the sandbox at `/` or `$HOME`, letting `files.*` tools read/write anywhere. Options: allowlist of permitted roots, restrict to paths under a configured base dir, or require explicit user confirmation for roots outside the default workspace dir. (Done — `rootPath` constrained by `AllowedRoots`.)
- [x] Security: fix `PathSandbox` symlink escape — `resolve()` uses `normalize()` but never `toRealPath()`, so a symlink inside the workspace pointing outside passes the containment check. Re-check the real path under `root.toRealPath()` before I/O. (Done in AG-40.)
- [x] Security: SSE `?token=` leaks the master token into URLs/logs — consider a short-lived per-run token for the log/stream endpoints instead. (Done in AG-40 — one-time `?ticket=` for `/log/stream`, `_t=` removed.)
- [x] Desktop packaging must set `AGENTICA_TOKEN` for the JavaFX shell — AG-88 launcher generates the per-launch token, passes it to the backend, and loads the ready URL in WebView.
- [ ] Generalize static asset serving beyond `/css/*` and `/js/*` if additional asset folders are added.
- [x] Decide whether launch scripts should auto-open the browser or only print the URL — Windows/macOS desktop launchers open WebView; `launch.sh` remains browser-mode for Linux/WSL.
- [ ] Add a basic smoke-test checklist for browser mode.
- [x] *(Landed, branch `sr-AG-62-tool-progress-sse`)* `tool_progress` SSE indicator is unreliable — debug end-to-end (tool emits `AgentEvent.ToolProgress` → `Routes` serialises `tool_progress` → `api.js` handler → `chat.js` chip render). Root cause: events flowed correctly end-to-end but rendered into the `display: none` collapsed result area; fixed with a visible progress bar + percent in the chip header, plus SSE queue drop logging and the fat-jar log4j class-poisoning fix that was blocking conversion entirely.

---

## Phase 1.5 — JavaFX WebView Thin Launcher

Goal: keep browser mode as the main development loop while adding a desktop-like packaged mode that reuses the same web UI.

- [x] Add JavaFX dependencies behind a Maven profile or configurable properties.
- [x] Add `agentica.DesktopLauncher` as a minimal JavaFX application.
- [x] First version should only open a `WebView` and load an already-running backend URL.
- [x] Validate rendering of current HTML/CSS in JavaFX WebView.
- [x] Validate frontend JavaScript execution.
- [x] Validate session loading and selection.
- [x] Validate new-session modal behavior.
- [x] Validate chat submit flow.
- [x] Validate streaming response rendering over SSE/fetch streaming.
- [x] Validate scrolling and textarea behavior.
- [x] Document any WebView incompatibilities before adding packaging complexity.

---

## Phase 2 — Full Agent Loop and Tool Runtime

Goal: replace the Phase 1 single-call loop with a safe plan→act→observe agent loop backed by the virtual shell and scoped tools.

> **Build order** (dependency-driven — see `agent_loop_runtime.md` §11): Virtual Shell foundations → `files.*` → `memory.*` → Permissions → Context Management → `llm.*` → Agent Loop → System Prompt → Debugging & Tests. The sections below are ordered accordingly.

### Step 1 — Virtual Shell Foundations

*`CommandAst`, `Tokenizer`, `Tool` trait, `PathSandbox`, `SessionScratchpad`, `CommandRegistry`, `VirtualShell`, `Presentation`*

- [x] Implement `CommandAst`: `case class Command(family, verb, args: Map[String, String])`.
- [x] Implement `Tokenizer`: hand-written `family_verb key=val` parser with quoted-string and escaped-quote support; return `Right(Command)` or `Left(ParseError)`.
- [x] Implement `Tool[I,O]` trait: `validate / execute / render` pipeline; independently testable per stage.
- [x] Implement `PathSandbox` utility: resolve `path=` args against `session.rootPath`, reject if result escapes sandbox; used by all file-touching tools.
- [x] Implement `SessionScratchpad`: session-scoped in-memory content cache, path-keyed, staleness check (`lastModifiedTime` comparison), LRU eviction (max 20 entries); `store()`, `get()`, `isStale()`.
- [x] Hold one `SessionScratchpad` per active session in `BackendServer` (`TrieMap[sessionId, SessionScratchpad]`); remove on session delete.
- [x] Add `scratchpad: SessionScratchpad` reference to `ExecutionContext`; also carries `rootPath`, `traceId`, `sessionId`, `scopeStore`.
- [x] Implement `CommandRegistry`: `dispatch()`, `helpIndex()`, `helpFor()`, `allSchemas()`; register all tools here at startup.
- [x] Add `help` command (handled directly in `CommandRegistry`, not a `Tool[I,O]`): `help` / `help <family>` / `help <family_verb>`; output in `AgentResponse` envelope.
- [x] Implement `VirtualShell`: `execute(rawCommand, ctx)` → `Tokenizer` → `CommandRegistry.dispatch` → `Presentation.render`.
- [x] Implement `Presentation` layer: `BODY_BUDGET_CHARS` constant (8000 at the time; raised to 15,000 in Oct 2026 — see `agent_loop_runtime.md` §4.5); route oversized bodies to `SessionScratchpad`; emit `try` suggestions with scratchpad ref; binary content → `<binary N KB mime/type>` placeholder.
- [x] Add substitution pass in `VirtualShell` (before dispatch): resolve `$scratch/<path>` refs in any arg value to full `String` content from `SessionScratchpad`.
- [x] Unit tests: tokenizer (all valid forms, all error cases, embedded newlines, multi-word quoted values), `PathSandbox` escape detection.

### Step 2 — `files.*` Tool Implementations

- [x] `files.read`: optional `lines=start-end` range arg; route to scratchpad if body exceeds the body budget (8000 at the time; 15,000 since Oct 2026); check staleness before re-reading.
- [x] `files.write`: permission scope check (see Step 3); confirm bytes written.
- [x] `files.list`: ls-style; args: `path`, `recursive` (default false), `all` (dotfiles, default false), `depth` (default 3), `pattern` glob; indented tree output with size and date.
- [x] `files.search`: grep-style; args: `query`, `path`, `recursive` (default true), `ignore_case` (default false), `lines_context` (default 2), `max_matches` (default 50), `include` glob, `regex` flag; skip binary files; `>` prefix on matching line. *(Superseded by the AG-31 hybrid contract — see `agent_loop_runtime.md` §7.5: `query, path, scope, ref, limit, cursor, mode, regex, recursive, include`.)*
- [x] `files.search` table-aware context expansion: a match window touching a `|` row grows to the enclosing contiguous Markdown table (cap 60 extra lines); overlapping/adjacent match windows merge into single non-duplicated regions.
- [x] `files.read` large-file guidance: results for bodies over the inline budget carry an actionable hint directing the model to `files.search` + `lines=` ranges; tool schema text documents the search-then-range workflow.
- [x] `files.stat`: file size, modified time, type.
- [x] Ensure all `files.*` tools run `PathSandbox` check before any execution.
- [x] Ensure tools use typed validation and structured presentation envelopes; no arbitrary shell execution.

### Step 2b — Automatic Scratchpad Chaining

*See `agent_loop_runtime.md` §4.7. All tool results are stored automatically in the scratchpad — no opt-in argument needed. File reads use path-keyed refs for staleness-aware caching; computed results (search, `llm.*`) use counter-keyed refs (`$scratch/__result_N__`) that increment per result. The model always has a stable `$scratch/` ref to pass to subsequent tools.*

- [x] Add `computedResultCounter: AtomicInteger` and `nextComputedKey(): String` to `SessionScratchpad`; key format is `"__result_N__"` where `N` increments per call (already stubbed in §4.6 class block).
- [x] Update `Tool.render()` signature to `render(output: O, ctx: ExecutionContext): ToolResult`; update all existing `Tool` implementations to match.
- [x] Update `FilesRead.render()`: always call `ctx.scratchpad.store(sourcePath, entry)`; for bodies within the body budget (8000 at the time; 15,000 since Oct 2026) return `ToolBody.Inline` with a `stored:` metadata entry; for large bodies return `ToolBody.ScratchRef` as before.
- [x] Update `FilesSearch.render()`: call `ctx.scratchpad.store(ctx.scratchpad.nextComputedKey(), entry)`; for small results return inline body plus counter-keyed `stored:` ref; for large results return `ScratchRef` only.
- [x] Update `[SCRATCHPAD]` section in `system_prompt.txt` to explain that all results include a `stored:` ref usable in subsequent tool arguments; remove `[CHAINING]` section (no longer needed — `store=true` arg eliminated).
- [x] Update unit tests: `FilesRead` on a small file → `Inline` body with a `stored:` metadata entry and path-keyed ref in scratchpad; `FilesRead` on a large file → `ScratchRef` only; `FilesSearch` on a small result → inline body with a counter-keyed `stored:` ref; counter increments correctly across multiple calls.

### Step 3 — `memory.*` Tools and Permissions

*`MemoryStore`, `memory.*`, `ScopeStore`, permission flow, UI modal*

- [x] Implement `MemoryStore` trait with `sessionId: Option[String]`; back with SQLite `memory_entries(session_id, key, value, updated_at)`; `session_id = NULL` reserved for Phase 5 global scope.
- [x] Implement `memory.set`, `memory.get`, `memory.list` using session-scoped `MemoryStore`.
- [x] Add `MemoryEntry` to `session/Models.scala`; create DB migration.
- [x] Implement `ScopeStore`: SQLite-backed `permission_grants` table; `Grant`, `GrantTTL`, `GrantDecision` types in `permissions/Models.scala`.
- [x] Add `AgentEvent.PermissionRequired(requestId, tool, path, options)` to `AgentEvent` enum in `AgentEngine.scala`.
- [x] Emit `PermissionRequired` SSE event from `VirtualShell` when `files.write` has no grant; handle in `Routes.scala` SSE serialiser.
- [x] Add a `PermissionCoordinator` backed by a `TrieMap[(runId, requestId), CompletableFuture[GrantDecision]]` shared with `Routes.scala`.
- [x] Add `POST /permissions/:runId` endpoint: resolve the exact `(runId, requestId)` future with the `GrantDecision`.
- [x] Block the agent virtual thread on each request's fresh `CompletableFuture.get(60, SECONDS)`; treat timeout as `Denied`.
- [x] On `Granted`: store grant in `ScopeStore` with chosen `GrantTTL`; continue execution.
- [x] On `Denied` or timeout: return `AgentResponse(error: permission_denied)`; log event.
- [x] UI: handle `permission_required` SSE event; show modal with **Allow once / Allow for session / Allow always / Deny** options; POST the decision and `requestId` to `/permissions/:runId`.
- [x] Add path traversal and workspace-boundary tests.

### Step 4 — Context Management

- [x] Add `contextBudgetTokens: Int = 8000` to `AppSettings` as an advanced hidden setting (not exposed in the Settings dialog).
- [x] Implement token estimation in `ContextManager`: `text.length / 4` per message.
- [x] Implement budget-aware history window: include messages newest-first until budget exhausted; system prompt, current user message, and in-flight tool results always included regardless of budget.
- [x] Log truncation events at `TraceLogger.debug` (`messagesDropped`, `budgetTokens`) when messages are dropped.
- [x] Workspace files enter context only via explicit `files.read` tool calls (no automatic injection in Phase 2).
- [x] Summarization of dropped messages: **deferred to Phase 5 Step 3 (staged compaction)**.
- [x] Add tests for context trimming behaviour (messages dropped correctly, priority order respected).

### Step 5 — `llm.*` Tool Implementations

*Depends on `LLMProvider.complete()` and `SessionScratchpad` being available*

- [ ] Implement `llm.summarize`, `llm.extract`, `llm.classify`: each constructs a fresh isolated message list, calls `LLMProvider.complete()`, persists no messages to `MessageStore`. *(Stub files exist; bodies not implemented.)*
- [ ] Record token usage for `llm.*` tool calls via `TokenAccounting.record`, building the value with an `LLMCallUsage` constructor (add a new `LLMCallKind` for these calls rather than a new accounting method).
- [ ] All `text=` args accept `$scratch/<path>` refs (resolved by substitution pass before dispatch).

### Step 6 — Agent Loop

*All of the above must be in place before the loop can be wired end-to-end*

- [x] Add `cancelFlag: AtomicBoolean` parameter to `AgentEngine.run()` and update `AgentLoop` and `Routes.scala`.
- [x] Add `maxAgentLoopIterations: Int` (default 20) to `AppSettings` as an advanced hidden setting (not exposed in the Settings UI).
- [x] Implement `ToolCallParser`: scan model response text for all `run(command="...")` occurrences; return `List[ToolCallResult]` (sum of `Success(ParsedToolCall)` and `Failure(ParseFailure)`); log parse failures as `TraceLogger.warn`; inject a structured `parse_failed` error result into `[TOOL RESULT]` for each failure so the model can self-correct (never silently drop — see `agent_loop_runtime.md` §3.6).
- [x] Implement multi-iteration plan→act→observe loop with cancellation check and max-iteration cap.
- [x] Inject tool results back as plain `user`-role turns prefixed with `[TOOL RESULT]`.
- [x] Dispatch commands through `VirtualShell` / `CommandRegistry`.
- [x] Detect `<done>` marker for final answer; soft fallback (accept + warn) if absent.
- [x] Emit `ToolCallStart` and `ToolCallResult` SSE events with command, args, rendered output, and duration.
- [x] Log each tool call via `TraceLogger` (command, args, status, durationMs, traceId, iteration).
- [x] Persist each tool call to `RunStore` immediately after execution (per-call, not end-of-run).
- [x] Native OpenAI function/tool calling with JSON arguments as the production path (textual `run(command=...)` protocol is retained only for non-production/scripted scenarios).

**Stop-hook citation verification increment (AG-58):**

- [x] Deterministic citation gate before final-answer persistence: explicit page provenance in converted Markdown; canonical source attribution for `files_read`/`files_search`; natural inline citation contract; session-scoped evidence ledger with bounded synthetic correction and fail-open `uncited` metadata.
- [x] Dynamic verification feedback for `.md` citation targets and page-only citations, plus retry-preamble sanitization so persisted/emitted answers contain only the revised answer.
- [x] Eval-harness citation measurement: per-answer `uncited`, aggregate `uncitedCount`, and `judgeEnabled=false` citation-only runs.
- [x] Model validation: Ornith and MiniCPM5 both reached 20/20 valid citations on the Even OPD citation sweep, with 0 uncited and no preamble/`.md` leakage.
- [ ] Remaining AG-58 deterministic checks beyond citation provenance: output schema compliance, unresolved-task checks, and broader minimum-evidence thresholds (future increment).

### Step 7 — System Prompt

*Depends on `CommandRegistry.helpIndex()` being finalized*

- [x] Create `backend/src/main/resources/system_prompt.txt` with `{{TOOL_INDEX}}`, `{{ROOT_PATH}}`, `{{TODAY}}` substitution slots (full template in `agent_loop_runtime.md` §8.1).
- [x] Load template once at `BackendServer` startup; substitute `{{TOOL_INDEX}}` from `CommandRegistry.helpIndex()`.
- [x] Apply `{{ROOT_PATH}}` and `{{TODAY}}` per-session in `ContextManager.assemble()`.
- [x] Grounding rules in system prompt: answer from context when available, retrieve with `files.search`/`files.read` when it is not (never answer document-fact questions from memory), abstain explicitly when information is genuinely absent; hard cap of 3 retrieval attempts per fact before declaring absence.

### Step 8 — Debugging and Tests

*Log viewer can be built in parallel with Steps 1–6; golden scenarios require a working loop*

- [x] Add file output to `TraceLogger`: write to `AppDirs.dataDir/logs/agentica.log` alongside stdout.
- [x] Standardise `TraceLogger` extra-field names across all call sites: `parseError` renamed from `reason` (done). `kind`/`tool`/`detail` on `llm_call_complete` (replaces the planned `callType`), `parentTraceId` (for `llm.*` tools), `decision`/`grantTTL` (permissions). `messagesDropped`/`budgetTokens` already correct.
- [x] Add `GET /log/stream` endpoint (authenticated): replay last 200 lines of `agentica.log` on connect, then stream new lines via poll. **Upgraded to WebSocket** (`@cask.websocket`, `WsHandler`/`WsActor`) to enable clean lifecycle events (connect, close, channel-closed cleanup).
- [x] Create `ui/log-viewer.html` + `ui/js/log-viewer.js`: connects to `GET /log/stream` as a WebSocket; renders lines with level colouring (WARN yellow, ERROR red); auto-scroll with pause toggle; client-side substring filter input; "Clear display" button. Includes reconnect logic and connection-status indicator.
- [x] Add **"Debug log"** button via dropdown menu (converted settings gear to kebab menu): calls `window.open('/log-viewer.html')`.
- [x] Serve `log-viewer.html` as a static route in `Routes.scala`.
- [x] Repurpose or replace `debug.js` for the log viewer page (deleted; replaced by `log-viewer.js`).
- [x] Implement `ScriptedLLMProvider`: takes `List[String]`, returns one per `stream()` call; use for all Phase 2 scenarios while system prompt is evolving.
- [x] Implement `JSONFileLLMProvider`: reads responses from `scenarios/<name>.json`, replays sequentially for golden scenario tests.
- [x] Add agent-loop replay test scaffolding (`GoldenScenarioRunner`: create temp workspace, run loop with mock provider, assert tool call sequence and final answer).
- [x] Add 8 golden scenarios using `JSONFileLLMProvider` (read_file, list_and_search, multi_tool_single_response, use_memory, search_with_error_recovery, iteration_boundary, deep_list, stat_and_summarize).
- [x] Add integration tests with a mock `LLMProvider` (GoldenScenarioTest exercises full agent loop end-to-end).
- [x] Render assistant message content as Markdown in the chat UI using `marked.js` (self-hosted at `ui/js/marked.min.js` for JavaFX WebView compatibility); streaming tokens are re-rendered on every `onToken` event.
- [ ] Add UI smoke tests for streamed agent events.

## Phase 3 — Agent Turn Persistence and Step Rendering

*Adds full trajectory capture for agent runs: intermediate LLM reasoning steps and tool calls are persisted and rendered both during live runs and on session reload.*

- [x] Add `AgentTurnStep` and `AgentTurn` case classes to `session/Models.scala` with `derives ReadWriter`.
- [x] Create `AgentTurnStore` (`session/AgentTurnStore.scala`): `init()` creates `agent_turns` SQLite table; `insert()` serialises `steps` as a JSON column; `listForSession()` deserialises and returns turns ordered by timestamp.
- [x] Wire `AgentTurnStore` into `AgentLoop`: accumulate `thinking` steps (one per iteration, from LLM response text) and `tool_call` steps (one per dispatched tool, capturing command, result, and wall-clock `durationMs`) in an in-memory `ListBuffer[AgentTurnStep]`. Persist the completed `AgentTurn` on `Final` (not on `Cancelled`).
- [x] Wire `AgentTurnStore` into `BackendServer`: instantiate, `init()`, pass to `AgentLoop` and `Routes`.
- [x] Add `GET /sessions/:id/agent-turns` route in `Routes.scala`: returns JSON array of `AgentTurn` records for the session.
- [x] Live run UI (`chat.js`): `onIteration` creates a new collapsible iteration block; `onToken` streams into the iteration's "thinking" div; `onToolStart` appends a clickable tool chip; `onToolResult` populates the chip result. Final answer is moved from the last iteration's thinking div into the main bubble on `onFinal`.
- [x] History reload (`chat.js` `loadHistory`): fetches `/messages` and `/agent-turns` in parallel; builds `assistantMsgId → AgentTurn` map; renders collapsed steps block above each assistant bubble.
- [x] CSS for agent step UI (`ui/css/main.css`): `.agent-steps` (collapsible outer block), `.agent-iter` (per-iteration section with left border), `.agent-thinking` (faded, gradient-clipped LLM text), `.agent-tool-chip` (monospaced command row + expandable result).
- [x] Session title UX: generate a 5–7 word title with a tool-free, non-reasoning LLM call on the first completed turn when the session still has a default `Session ...` title; fall back to the deterministic heading/user-text heuristic on failure; persist it via the `final` SSE event; show the title in the sidebar and chat header; show creation timestamp below working folder metadata.
- [x] Manual session rename: add `POST /sessions/:id/title`, a rename modal, chat-header click-to-rename, and sidebar double-click-to-rename.
- [x] Tests: `AgentTurnStoreTest` (7 tests — empty list, round-trip, step serialisation, session scoping, timestamp ordering, fields, unicode); trajectory tests in `AgentLoopTest` (6 tests — single-shot, one tool call, two tool calls, multi-iteration, result content, cancelled run).
- [x] Token stats panel on assistant messages: chart icon in actions bar toggles an inline panel showing **Tokens In**, **Tokens Out**, **Total Time** (seconds), and LLM call count; stats are aggregated from `GET /sessions/:id/token-usage` grouped by `traceId`; fetched in parallel on history reload, asynchronously after `onFinal` on live runs. Turns that transcribed document pages also break the token rows down by `kind` (`↳ Text (N calls)` / `↳ Vision (N pages)`), showing `not reported` when the provider omitted usage.

---

## Phase 4 — Decision Model Integration (before memory work)

Goal: convert the AG-63 runtime into bounded, measured control signals, taking
the best-evidenced decisions first and stopping before the memory write path.
Scope and fit evidence: `docs/decision_model_runtime.md` §7.

**Ordering principle:** every consumer ships in shadow mode first and is
promoted only on its own measured agreement and calibration. Decisions are
probability inputs with conservative thresholds and deterministic fallbacks —
never sole arbiter.

### Step 1 — Runtime spike and benchmark evidence (AG-63)

*In-process CPU decision model behind a model-agnostic API, vendor-validated numerics, and a reusable bake-off harness. Provisional shadow candidate: `decima-base-clean-int8` — evidence, licensing and caveats in `docs/decision_model_runtime.md`.*

- [x] Implement `InternalDecisionModel` API with `choice`/`noul`/`score` kinds, explicit profile dispatch, truncation flag and latency reporting.
- [x] Implement Julia and decima profiles over ONNX Runtime + DJL tokenizers; config-driven decima loading (prefixes, temperature, budgets, ordinal head).
- [x] Vendor parity fixtures and JVM-vs-Python probability tests for Julia and all three decima variants.
- [x] Bake-off harness: config-driven providers (local folders and hosted endpoints), multi-corpus loading, parity fixtures as a reference-distribution benchmark, mean p(gold), per-family accuracy, option-order flips, latency percentiles, failure detail.
- [x] Benchmark corpora: Agentica 31-case, decima vendor 75-case, SO-Arena 992-case subset with deterministic extractor.
- [x] Architecture, results, licensing and fit analysis write-up: `docs/decision_model_runtime.md`.

### Step 2 — Shadow the eval judge and measure agreement before gating (AG-64)

*Highest-evidence consumer: binary pass/fail and rubric scoring at the existing judge seam. Shadow only — logs decisions, gates nothing.*

- [x] Config-driven judge backtest (`decision-config.json`, any provider): frozen sample from real qwen-judged eval runs, six rendering variants per provider, per-case results and manual-verification UI, outputs under the data directory.
- [x] Three-model comparison on the frozen sample (decima-base-clean, julia-1.5, hosted elephant-1): agreement, partial recall/leniency, per-class recall, calibration ordering, binary recall/false alarms and latency — `docs/decision_model_runtime.md` §5.
- [x] Human adjudication of a 50-case subset via the run-level `verify.html`, document-grounded rather than reference-grounded; transcription-vs-answering error split recorded (§5.6).
- [x] Decision recorded: **no eval-judge integration**. Human labels show qwen agreeing 26/50 (8/16 questions) because it judges against the reference alone, while elephant-1 tracks document-grounded judgment at 48/50 (15/16). The gap is judge grounding, not model insertion; the backtest tooling stays as reusable infrastructure.

**Closed (AG-64).** No online shadow wiring, gate flag, or promotion criteria: the consumer itself is not viable. Follow-ups: eval-judge grounding (document-aware rubric/evidence) and VLM transcription fidelity (chart labels/footnotes).

### Step 3 — Add an advisory completion check behind the Stop hook (AG-58 follow-up)

*The deterministic Stop-hook checks stay primary; the decider is advisory evidence, never a blocker. Judge-backtest evidence for this shape: hosted `elephant-1` `binaryLenient` 97/100, 9/9 wrong caught, 3/91 false alarms; local models collapse on that framing. This is a decision-model consumer layered on the deterministic Stop-hook work tracked under Phase 2 Step 6.*

- [ ] Add an optional advisory decider tier to the Stop-hook verification: `noul` completion judgment logged alongside the deterministic verdicts, never overriding them.
- [ ] Analysis on real runs: agreement between decider, deterministic verdicts and human adjudication; whether the advisory tier adds signal worth keeping.

### Step 4 — Provision local models generically: detection, availability UX, lazy download (AG-66)

*Everything before this step degrades silently in dev tooling; everything after it is user-facing. Generic infrastructure shared with Whisper (AG-51) and the Phase 5 embedding models — decision models are the first registered entries. Hosted providers (Valar) need only an API key and are not registry entries.*

- [ ] Model registry: declared entries (id, artifact layout, source, pinned revision + checksum, size, license note, consuming features); decision models registered first.
- [ ] Startup detection and cached availability verdict per registered model, surfaced in the Settings UI and `deps.check` (`DocToolDetector` pattern).
- [ ] Structured unavailable-errors with exact remediation (folder, files, source) when an explicitly enabled feature's model is missing; silent graceful degradation otherwise.
- [ ] Lazy download with progress, resume and integrity verification, shared across model types.
- [ ] Tests: detection correctness for present/partial/missing artifact layouts; structured error content; download integrity failure paths.

### Step 5 — Shadow adaptive retrieval stopping on real search loops (AG-65)

- [ ] Add shadow stopping decisions at retrieval-round boundaries: after each round, decide enough-evidence vs search-again from the accumulated evidence; record probabilities, truncation and latency in OTLP traces without altering behavior.
- [ ] Analysis on real sessions: shadow decisions vs outcomes — futile rounds, rounds per query, retrieval latency, answer quality on the eval harness.
- [ ] Implement gated adaptive stopping with a conservative threshold and deterministic fallback to current behavior, behind a config flag.
- [ ] Corpus routing stays out of scope: current evidence is negative (0/2); revisit only with a dedicated routing corpus.

### Step 6 — Build chunk-relevance and fact-conflict corpora before any gating (AG-59, AG-19)

- [ ] Labeled chunk-relevance corpus from real retrieval traces (query, chunk, relevant?), sized to evaluate the AG-59 shape.
- [ ] Labeled fact-conflict corpus (existing fact, candidate, add/update/invalidate/skip) once AG-49 produces candidates.
- [ ] Bake-off both corpora; decisions on building the AG-59 pruning gate and write-path gating only from those results.

### Step 7 — Decide how to handle states longer than the token budget

*The hosted `elephant-1` (16K context, 0/100 truncated on the judge sample) removes this constraint for the eval-judge task at the cost of latency and per-call billing; the open question is local/offline shapes.*

- [ ] Validate a summarize/window strategy for long decision inputs, using the truncation measurements from Steps 2 and 5.
- [ ] If windowing is insufficient: evaluate a longer-context variant on the same harness (decima-agent — encumbered lineage — or a scoped mmBERT training project).

### Explicit non-goals

- No sole-arbiter gating; the LLM judge remains authoritative for open-ended critique.
- No decision-model dependency in the retrieval failure path — it must degrade to current deterministic behavior.
- AG-61 notify-on-delta waits for AG-50 (scheduled triggers) and lands with memory work.

---

## Phase 5 — Memory

Goal: persistent memory across sessions, implementing epic AG-5 — episodic recall of past conversations, semantic memory of extracted facts, working-memory compaction, prospective memory (scheduled triggers), and procedural memory (skills). All memory data stays local in the existing SQLite stores; no external services.

*Ordering: retrieval substrate first (everything else indexes into it), then episodic recall, compaction, write path, prospective, procedural. Decision-model gates are adopted only where Phase 4 evidence supports the shape; otherwise deterministic or LLM-based fallbacks.*

### Step 1 — Hybrid semantic retrieval substrate (AG-48)

*Extends the landed AG-31 FTS5 machinery — fusion and corpus additions, not parallel infrastructure.*

- [ ] Embedding store for workspace/document chunks: sqlite-vec or plain table with in-Scala cosine (brute force is fast at document scale); configurable embedding endpoint.
- [ ] Benchmark candidate embedders (nomic-embed-text vs EmbeddingGemma 2) on doc-eval before choosing.
- [ ] RRF fusion of lexical (FTS5 BM25) and vector ranked lists inside the existing `files.search` retrieval path; structure-aware chunking; compact ranked source-linked results (zg reference design).
- [ ] Incremental indexing with supersede rules, consistent with the AG-31 refresh-on-search design.
- [ ] Tests: fusion ordering on fixture corpora; incremental index consistency after edits; retrieval quality spot-checks on doc-eval.

### Step 2 — Episodic memory: cross-session transcript recall (AG-39)

- [ ] Index `messages`/`agent_turns` from past sessions as an additional corpus in the hybrid index; scope rules (cross-session by default for explicit history questions, optionally workspace-scoped first).
- [ ] Compact retrieval units — session summaries or turn-level chunks rather than raw transcripts; pairs with Step 3 summarization.
- [ ] Verification: seed a fact in one session, confirm a new session retrieves and cites it (eval-style test).

### Step 3 — Working memory: staged compaction pipeline (AG-57)

- [ ] Stage 1 lossless pruning of superseded tool outputs: replace raw bodies with provenance pointers; full unpruned history preserved in session storage for audit/replay.
- [ ] Stage 2 structured distillation of verbose JSON/table outputs without an LLM.
- [ ] Stage 3 lossy LLM summarization only when Stages 1–2 cannot recover sufficient headroom; preserve core goal, constraints and open questions.
- [ ] Circuit breakers: max compaction attempts per turn; minimum token reserve for the incoming model response.
- [ ] Decision-model integration for compaction triggering/candidate selection only where Phase 4 evidence supports it.

### Step 4 — Semantic memory write path: fact extraction (AG-49)

- [ ] Extraction pass over closed sessions or turn batches producing atomic candidate facts (user preferences, project decisions, environment facts, doc-derived knowledge) with provenance links to source session/turn.
- [ ] Typed fact schema and store; facts indexed into the hybrid retrieval corpus — same engine as Step 1, different corpus.
- [ ] Trigger policy: session end, on-demand (`memory_consolidate` tool), or scheduled.
- [ ] Write-time decision gate (add/update/invalidate/skip): integrate the decision model only if the Phase 4 Step 6 fact-conflict corpus validates the shape; conservative heuristic or LLM judgment until then — never blind append.

### Step 5 — Prospective memory: scheduled triggers and delta filtering (AG-50, AG-61)

- [ ] Schedule store: fire-time (cron expression or timestamp), optional condition, target session, intent text, recurrence, enabled flag; missed-fire policy (catch-up vs skip).
- [ ] Thin-host background timer injecting synthetic user messages at fire-time, reusing the shared agent factory (same providers, tools, memory, permissions); synthetic turns pass through PermissionMiddleware.
- [ ] Agent-facing schedule tools: create/list/cancel reminders from chat.
- [ ] `notify_on_delta` execution condition (AG-61): silent logging when no actionable delta, user-facing notification only on delta.
- [ ] Proactive routine suggestions (AG-61): propose recurring routines from indexed documents/notes; user approval registers the trigger.
- [ ] Shadow-evaluate the decision model on "actionable delta?" `noul` judgments before any filtering depends on it.

### Step 6 — Procedural memory: skill files and evolved skills (AG-26, AG-53)

- [x] *(Landed, branch `sr-AG-26-skill-files`)* Skill file support (AG-26): spec-compliant `SKILL.md` discovery from user skills and bundled classpath resources, prompt index, `skills_list` / `skills_read`, path/size validation, bundled `skill-creator` / `meeting-notes`, fixtures, and docs.
- [ ] WikiSkill loop (AG-53): maintainer compiles run traces into a pattern wiki (AG-49 fact store, `pattern` fact type with provenance); proposer patches SKILL.md; eval harness validates; keep/rollback per patch — wiki never resets.
- [ ] Rejection memory: rejected edits recorded as `rejected_pattern` facts, injected into the proposer's context as negative constraints.
- [ ] Pilot on PDF Q&A: deterministic citation verification plus the existing doc-eval harness as the validation gate; per-task-type score slices so a patch helping one type and regressing another is detected.
- [ ] Held-out labeled set kept off the validation path; contract-style tests on skill invariants.

### Non-goals / notes

- AG-59 post-retrieval pruning and write-path decision gating depend on the Phase 4 Step 6 corpora; build those gates only if the evidence supports them.
- AG-32, AG-36, AG-55 (done) remain deterministic heuristics; adaptive stopping (Phase 4 Step 5) subsumes AG-55's intent with a learned gate once promoted.

---

## Phase 6 — Documents, Browser, and Cloud Providers

Goal: expand capabilities beyond chat/files with document processing, browser automation, and cloud LLM providers.

### Document Tools

*Full architecture in `docs/document_processing.md`. Markdown is the canonical interchange format between the AI layer and all renderers. Ingestion is Vision-First: each format is rendered to images by a JVM-native renderer (PDFBox for PDF, POI XSLF for PPTX, LibreOffice headless for DOCX) and then converted to Markdown by the Vision LLM. Output rendering uses LibreOffice headless for all Markdown/DOCX → DOCX/PDF conversions, and docx4j for template filling and in-place OOXML editing. LibreOffice is the only required system install.*

#### Stage A — External Dependency Detection and Font Initialization ✓

- [x] Implement `DocToolDetector`: check the `soffice` binary at startup; cache result; expose via `deps.check` agent tool and Settings UI panel.
- [x] Infrastructure for structured errors: `DocToolDetector.installInstructions` provides install guidance; document tools (Stage B/C) will use this to return user-friendly errors when LibreOffice is missing.
- [x] Download Liberation font files (open-source substitutes: Sans → Arial, Serif → Times New Roman, Mono → Courier New). Proprietary fonts (Calibri, Aptos, Segoe UI) are not bundled — warned at startup.
- [x] Register bundled fonts with AWT at startup (PDFBox/POI XSLF font embedding uses raw bytes from `DocFontLoader.loadedFonts` at render time); log registered families; warn if font resources missing.

#### Stage B — Vision-First Document Ingestion

*Implements `files.read_pdf_to_markdown`, `files.read_docx_to_markdown`, `files.read_pptx_to_markdown` via a shared Vision pipeline. PDFBox and POI XSLF dependencies added. Each tool persists the assembled Markdown as `<document>.md` (e.g., `report.pdf` → `report.md`) alongside the source file; subsequent calls reuse the cached file if the source has not been modified (last-modified timestamp comparison).*

- [x] Define `PageRenderer` abstraction: `def renderToImages(path: Path): List[Array[Byte]]` — returns ordered PNG byte arrays.
- [x] Implement `PDFPageRenderer` using PDFBox: `Loader.loadPDF` → `PDFRenderer.renderImageWithDPI(pageIndex, dpi=150)` → PNG bytes per page.
- [x] Implement `PPTXSlideRenderer` using POI XSLF: `XMLSlideShow` → `slide.draw(Graphics2D)` on a target-DPI `BufferedImage` → PNG bytes per slide.
- [x] Implement `DOCXPageRenderer` using LibreOffice headless: `soffice --headless --convert-to png --outdir <tmp>` → read PNG files in page order.
- [x] Implement `PageVisionTranscriber`: base64-encode each image → call VLM `completeVision()`; collect per-page Markdown; assemble with `---` separators.
- [x] Add vision support to `LLMProvider`: `completeVision(base64Image, prompt)` and `supportsVision` flag; implemented in `OpenAIProvider`.
- [x] Return structured error if neither VLM nor LLM supports vision.
- [x] Support `enrich_images=false` arg: skip VLM, return stub Markdown with `[page N: vision enrichment skipped]` placeholders.
- [x] Rename `files.read_pdf` → `files.read_pdf_to_markdown`; write assembled Markdown to `<source>.md`; on subsequent calls compare source vs `.md` last-modified timestamps — regenerate only if source is newer; return path to `.md` file. Permission-gated (writes to source directory).
- [x] Rename `files.read_docx` → `files.read_docx_to_markdown`; same persist + staleness + permission logic; LibreOffice availability check with structured error.
- [x] Rename `files.read_pptx` → `files.read_pptx_to_markdown`; same persist + staleness + permission logic.
- [x] Use separately configured VLM provider (Settings → VLM tab) for vision calls; fall back to primary LLM if VLM not configured (`ExecutionContext.vlmProvider`, built in `BackendServer.buildVLMProvider`).
- [x] Production VLM default: reasoning disabled on the dedicated VLM path (`reasoning_effort: "none"` + `chat_template_kwargs.enable_thinking=false` sent on every chat/vision request when the VLM provider is configured; not applied to the primary-LLM fallback). Default model `lfm3-vl-2b`. ~6× faster transcription vs reasoning-on with equal fact accuracy per `VLMCompareTest` benchmark; known trade-off: weaker value extraction from chart-heavy pages.
- [x] `PageVisionTranscriber.transcribePages`: reusable per-page transcription entry point shared by document tools and the evaluation harness.
- [x] Vision token visibility: `completeVision` returns `VisionResult(markdown, promptTokens, completionTokens, latencyMs, finishReason)` with `None` counts when the provider omits usage; `transcribePages` reports each page through `onPageResult`; document tools persist one `token_usage` row per page (`kind='vision'`, `tool`, `NULL` when unreported) via `TokenAccounting.record`; `VLMCompareTest` records per-page and per-combo usage plus truncation counts in `results.json` and the summary/totals tables.
- [x] Evaluation infrastructure (`EvalHarness` + `DocEvalTest`, opt-in via `eval-config.json`): per-provider answer generation across session types (`all-questions-per-session`, `all-questions-per-session-shuffled`, `one-question-per-session`), separate judge model (no tool schemas on judge calls), `VALAR_API_KEY` env auto-resolution when judge URL is Valar, per-question `toolCalls`/verdicts persisted to `questions.json`, `result_summary.txt` rollups with direct-vs-derived splits, tool-call metrics, content-addressed Markdown cache reuse, and `run-eval-loop.sh` multi-provider runner.
- [x] `MarkdownScorer` expected-facts checker (`src/test/scala/agentica/misctests/`): per-page transcription quality — word ratio, token overlap, heading/table counts, expected-fact outcomes (pass-cell/line/terms, partial, wrong, misplaced, missing); `VLMCompareTest` runs model/prompt comparisons with persistent artifacts and offline rescoring.
- [x] Tests: `PDFPageRendererTest` (mock `completeVision`, PDFBox rendering, one section per page, `stubMarkdown`); `FilesReadToMarkdownTest` (`.md` generation, cache hit, staleness re-generation, small-cache rejection, `enrich_images=false`, permission denied/granted, VLM-over-LLM preference, vision-unsupported error, render) with PDF/DOCX/PPTX fixtures in `src/test/resources/files/`; `DocEvalTest` + `EvalHarness` for opt-in LLM-backed Q&A evals.

#### Stage C — Free-Form Document Generation

- [ ] Implement `files.write_markdown`: write Markdown content to a sandboxed path; confirm bytes written; permission-gated like `files.write`.
- [ ] Implement `files.markdown_to_docx`: invoke `soffice --headless --convert-to docx <input.md> --outdir <tmp>`; return output path.
- [ ] Implement `files.markdown_to_pdf`: invoke `soffice --headless --convert-to pdf <input.md> --outdir <tmp>`; return output path.
- [ ] Tests: mock `ProcessBuilder` for LibreOffice; verify arg construction, output path handling, and non-zero exit handling.

#### Stage D — Template-Based DOCX Generation + In-Place Editing (docx4j)

- [ ] Add `docx4j` Maven dependency.
- [ ] Implement `files.list_templates`: scan workspace `templates/` directory for `.docx` files; return names and placeholder keys extracted from each template.
- [ ] Implement `TemplateEngine` (docx4j): load `.docx` template, accept `Map[placeholderKey, content]`, fill structured document tags or `{{key}}` text markers, write filled DOCX to output path.
- [ ] Implement `files.fill_template`: validate template exists, accept key→value content map from agent, invoke `TemplateEngine`, return output path; permission-gated.
- [ ] Support optional `convert_to_pdf=true` arg: pipe filled DOCX through LibreOffice headless.
- [ ] Implement `DocxSectionLocator`: given a loaded docx4j `WordprocessingMLPackage`, locate a target paragraph block via (in priority order): (1) named SDT (`<w:tag w:val="..."/>`), (2) heading text match (`<w:pStyle val="HeadingN">` + text comparison), (3) proximity text search. Return structured error (listing attempted strategies) when no anchor is found rather than making a best-guess replacement.
- [ ] Implement thin Markdown-to-runs converter: handle `**bold**` → `<w:b>`, `*italic*` → `<w:i>`, plain text → unstyled run; copy `<w:rPr>` from first existing run of the target paragraph as the style prototype for all inserted runs.
- [ ] Implement `files.edit_docx path=... section="..." content="..."`: locate section via `DocxSectionLocator`, replace paragraph block using Markdown-to-runs converter, save to path; permission-gated.
- [ ] Implement `files.patch_docx path=... patches=[{section, content}, ...]`: apply all section replacements in a single docx4j pass (more efficient than repeated single edits); return output path; permission-gated.
- [ ] Tests: fixture `.docx` templates with known placeholders (SDT, heading, proximity); verify fill accuracy; verify PDF conversion path; verify `edit_docx` preserves surrounding paragraphs and `<w:rPr>` styles; verify `patch_docx` applies all patches atomically; verify structured error when no anchor found.

#### Stage E — PPTX In-Place Editing and Generation (Apache POI XSLF — deferred)

- [ ] POI XSLF Maven dependency is already present from Stage B — no additional install needed.
- [ ] Implement `files.edit_pptx path=... slide=N shape="..." content="..."`: open existing `.pptx`, find shape by slide index + shape name/title, replace `XSLFTextRun` content preserving run formatting, save back; permission-gated. *(Same dual-layer principle as DOCX editing — Vision LLM for reading/reasoning, POI for writing.)*
- [ ] Implement `files.write_pptx`: accept slide structure from agent (title, bullet content per slide), generate `.pptx` from scratch via POI XSLF.
- [ ] *(Blocked: begin after Stage D DOCX pipeline is proven stable.)*

#### Stage F — Integration Tests

- [ ] Add golden scenario: read PDF → generate DOCX report via Pandoc.
- [ ] Add golden scenario: read DOCX → extract content → fill branded template via docx4j → export PDF.
- [ ] Add fixture files for PDF, DOCX, PPTX with known content for deterministic test assertions.
- [ ] Keep Excel deferred until a safe tool surface is designed.

### Browser Tools (Playwright)

- [ ] Add `playwright-java` dependency.
- [ ] Implement `browser.open` tool: fetch URL, render JS, return page text.
- [ ] Implement `browser.select` tool: extract content by CSS selector.
- [ ] Add Playwright browser detection/installation helper.
- [ ] Add browser-tool tests with local HTTP server fixtures.

### Settings Redesign — Tabbed UI + VLM Configuration

*Implemented: tabbed interface with separate LLM and VLM configuration (`AppSettings.vlm*`, `apiKey`, `debugMode`, `vlmParallelism`).*

- [x] Redesign settings modal as tabbed UI with three tabs: **General**, **LLM**, **VLM**.
  - **General tab:** Theme, Show status line.
  - **LLM tab:** Server URL, API Key, Model, API Mode (Chat Completions / Responses).
  - **VLM tab:** Server URL, API Key, Model. When empty, falls back to primary LLM.
- [x] Add `vlmServerUrl`, `vlmApiKey`, `vlmModel` fields to `AppSettings`.
- [x] Add `apiKey` field to `AppSettings` for LLM API key (currently only via `LLM_API_KEY` env var).
- [x] Update `SettingsStore` to serialize/deserialize new fields.
- [x] Update `BackendServer`: construct a separate VLM `LLMProvider` from VLM settings when configured; pass to document tools via `ExecutionContext`.
- [x] Update settings UI HTML (`index.html`): replace flat form with tabbed layout.
- [x] Update `settings.js`: handle tab switching, new fields, save/load.
- [x] Default LLM server URL to `http://172.23.64.1:1234` and model to `google/gemma-4-12b-qat`; VLM URL defaults to empty (falls back to primary LLM) and VLM model defaults to `lfm3-vl-2b`.

### LLM Providers and Secrets

- [ ] Stabilize llama.cpp provider as a power-user option.
- [ ] Add cloud OpenAI provider configuration.
- [ ] Add Anthropic provider configuration.
- [ ] Implement OS-keychain-backed secret storage.
- [ ] Ensure secrets are never stored in SQLite or plain files.

---

## Phase 7 — Vision and Audio

Goal: add vision and audio capabilities using multimodal LLMs and external transcription tools.

### Vision Tools

- [ ] Implement `vision.describe` tool using multimodal LLM (base64 image → LLM).
- [ ] Implement `vision.extract_text` tool (OCR via LLM or Tesseract).
- [ ] Add vision-tool tests with fixture images.

### Audio Tools

- [ ] Implement `audio.transcribe` tool (Whisper CLI subprocess with graceful fallback).
- [ ] Add audio-tool tests with fixture audio files.

---

## Phase 8 — Packaging

Goal: bring the JavaFX WebView thin launcher to full standalone operation and package for distribution.

### Stage 5A — Launcher Starts Backend

- [x] Choose launcher strategy: child JVM process first, embedded backend later if needed. (AG-88: `DesktopBackend` child JVM.)
- [x] Generate or choose a local bearer token at launcher startup. (AG-88: random per-launch token, `AGENTICA_TOKEN` override.)
- [x] Choose an available local port at launcher startup. (AG-88: random ephemeral port, `AGENTICA_PORT` override.)
- [x] Start backend with `AGENTICA_PORT`, `AGENTICA_TOKEN`, and `AGENTICA_UI_ROOT` set.
- [x] Load `http://127.0.0.1:<port>/#token=<token>` in WebView.
- [x] Forward backend logs to log files. (AG-88: `desktop-backend.log` under app logs.)
- [x] Shut down backend when the JavaFX window exits.
- [x] Show a useful error screen if backend startup fails.

### Stage 5B — Native Integration Bridge

- [ ] Add optional JavaScript-to-JavaFX bridge for packaged mode.
- [ ] Implement native directory chooser through JavaFX.
- [ ] Return full selected folder path to the existing web UI.
- [ ] Keep browser-mode folder picker/text input fallback intact.
- [ ] Ensure the bridge is unavailable or safely ignored in plain browser mode.

### Stage 5C — Packaging Exploration

- [x] Generate a minimal custom JRE with `jdeps` + `jlink` under `-Pdist` (AG-56); `launch.sh`/`launch.bat`/`launch.command` prefer it and fall back to system `java`.
- [x] Decide whether JavaFX builds are per-OS artifacts or bundled runtime images. (AG-88: per-OS fat jar + bundled JRE zip.)
- [x] Add Maven profile for desktop launcher main class. (AG-88: launchers invoke `agentica.DesktopLauncher` via `-cp`; desktop platform profiles added.)
- [x] Add JavaFX platform classifier handling for Linux, Windows, macOS Intel, and macOS ARM. (AG-88: `desktop-win`, `desktop-mac`, `desktop-mac-arm` profiles; Linux default retained for CI.)
- [x] Add GitHub Actions release workflow for Windows/macOS desktop zips (AG-88).
- [ ] Test desktop launcher on Linux.
- [ ] Test desktop launcher on Windows. (AG-88 manual smoke pending; CI builds artifact.)
- [ ] Test desktop launcher on macOS if available. (AG-88 manual smoke pending; CI builds artifacts.)
- [ ] Revisit `jpackage` after launcher compatibility is proven.

---

## Phase 9 — Retrieval, Excel, and Workflow Refinement

Goal: improve long-context behavior and add richer workflow support.

- [ ] File indexing, retrieval-augmented context selection and global/session-level search — consolidated into Phase 5 Steps 1–2 (AG-48, AG-39).
- [ ] Design safe Excel tool surface.
- [ ] Implement Excel read tools after design review.
- [ ] Implement Excel write/update tools after design review.
- [ ] Add advanced workflow primitives.
- [ ] Refine streaming and cancellation semantics.
- [ ] Improve cost/token dashboards.

---

## Phase 10 — Hardening and Ecosystem

Goal: improve isolation, extensibility, collaboration, and advanced product capabilities.

- [ ] Add OS-level sandboxing options.
- [ ] Design plugin/tool ecosystem.
- [ ] Add multi-agent orchestration.
- [ ] Add optional cloud sync.
- [ ] Add advanced permission policies.
- [ ] Add voice input/output if useful.
- [ ] Add real-time collaboration if product direction requires it.

---

## Future Enhancements

Ordered by enables-most → cost-per-point → trigger-driven. Items 1–3 land as middleware components after the first ticket; re-run doc-eval after to measure loop/token deltas before continuing.

**Tier 1 — cheap, unblocking, measurable:**

- [ ] Tool-call middleware chain in `AgentLoop` (enabling refactor) — ticket: "Extract a tool-call middleware chain in AgentLoop". Ordered before/after interceptors around tool dispatch; `PermissionCoordinator` becomes first `before` slot. Enables loop guard, compression, OTLP, keychain as drop-in components (pattern: NeMo Relay middleware).
- [ ] Failure-loop guard + micro-skills (experience-driven cost control) — ticket: "Experience-driven cost control: failure-loop guard + micro-skills". Loop guard lands first (mechanical version of the 3-attempt cap, as a `before` middleware); micro-skills defers within the ticket to Tier 3 (needs accumulated session traces; benefits from middleware existing) (pattern: https://arxiv.org/abs/2610.22732, https://github.com/microsoft/TokenEconomizer). Tool pruning evaluated and rejected.
- [ ] Tool-result compression with recovery (Caveman pattern) — ticket: "Compress oversized tool results with fail-closed per-type compressors". `Compressor` registry in `Presentation`/`after` middleware: table/JSON/log-dedupe transforms, fail-closed (ambiguous → pass original), original always recoverable via scratchpad handle (pattern: https://github.com/JuliusBrussee/caveman).

**Tier 2 — structural, bigger payoff:**

- [x] *(Landed, branch `sr-AG-31-hybrid-retrieval`)* Hybrid lexical retrieval over workspace + stored content (FTS5 BM25 + grep, RRF) — ticket: AG-31 "Hybrid retrieval over scratchpad + indexed documents". Design locked in `docs/agent_loop_runtime.md` §7.5. One `files_search` tool with `scope=workspace|stored` and `ref=` drill-down (no separate `scratch_search`); incremental refresh-on-search (no build trigger); raw-doc text-layer indexing with VLM conversion on demand and a supersede rule; budget-driven paging (`Displaying: N of M`, `For more entries, use:`); true-LRU scratchpad eviction. Semantic/embedding retrieval (vector arm + RRF + separate tool) is a follow-up ticket; candidate embedders: nomic-embed-text vs EmbeddingGemma 2 — benchmark on doc-eval before choosing.
- [x] *(Landed, branch `sr-AG-35-otlp-trace-export`)* Dev-time OTLP trace export (Phoenix/Langfuse) (AG-35) — optional `AGENTICA_OTLP`-gated spans over `AgentLoop`/provider/tool calls using `gen_ai.*` and OpenInference semantic conventions with mandatory `session_id` and `run_id` attribution; `docker-compose.dev.yml` with Arize Phoenix. Unset = zero overhead, no exporter initialized. Production stays local-only.
- [x] *(Implemented, branch `sr-AG-71-web-search-tool`, pending review)* Web-search primitive (AG-71) — `web_search` returns ranked title/URL/snippet results; keyless Bing RSS/DDG Lite/Mojeek/Wikipedia fan-out with RRF and circuit breakers; ordered keyed cascade across Brave/Tavily/You.com/SerpApi with failure-only keyless fallback; domain-restricted search with native Tavily filtering and host-level enforcement; `web_fetch` for bounded, SSRF-guarded static-page reading plus shared `DocumentIngestion` for remote PDF/DOCX/PPTX with workspace `downloads/` or ephemeral conversion, PDF text-layer fallback, and cached-filename citations; settings UI plus authenticated non-persisting strict validation endpoint; hash-derived run-scoped scratchpad diagnostics. Browser automation remains a separate future primitive.
- [x] *(AG-75, closed)* Scratch-range reading for converted web documents and page-aware citations — closed as superseded by AG-76; persisting remote documents in the session workspace makes them range-readable through `files_read` with page anchors.
- [x] *(Landed, branch `sr-AG-76-semi-persistent-workspaces`)* Semi-persistent ephemeral workspaces for folderless sessions — per-session workspace under `AppDirs.stateDir`, lazy `downloads/`, `workspaceKind`, temporary-workspace UI, remote document persistence, and session-deletion cleanup. Expiry/orphan cleanup is owned by AG-77.
- [x] *(Landed, branch `sr-AG-77-startup-maintenance-runner`)* Startup maintenance runner for local housekeeping tasks — ordered, failure-isolated startup tasks; owns ephemeral-workspace expiry, orphan cleanup, and cleanup failure isolation.

**Tier 3 — when the trigger arrives:**

- [ ] OS keychain for provider/API secrets (javakeyring) — ticket: "Store provider/API secrets in the OS keychain (javakeyring)". `APIKeyService` over macOS Keychain / Windows Credential Manager / Secret Service, env var → keychain → config fallback order (https://github.com/javakeyring/java-keyring). Pair with the Phase 1 security sprint (dev-token, symlink, SSE tokens) — same code neighborhood. Server vaults (Keyorix et al.) evaluated and rejected for local use.
- [ ] Background task inbox: async agent work + approval queues (Pizza Bot pattern) — ticket: "Background task inbox: async agent work with approval queues". Threads as resumable units of work; pending permissions surface as Action-queue items via `PermissionCoordinator`; scheduled/webhook triggers in Phase 2 (pattern: https://www.infoq.com/news/2026/10/pizza-bot-ai-agents/). Feature-size — schedule as a release milestone, not an incremental.

---

## Near-Term Recommended Next Steps

- [x] Phase 4 Step 2 (AG-64): closed — no eval-judge integration. Human labels: qwen 8/16 questions, elephant-1 15/16; the gap is judge grounding, not model choice.
- [ ] Eval-judge grounding: document-aware rubric/evidence so document-verified additions are not penalised (new ticket, AG-28 adjacent).
- [ ] VLM transcription fidelity: validate chart labels and footnotes against `*.facts.json`; date/number mismatches must be checked against the Markdown before being called hallucinations (new ticket).
- [x] Phase 1 security hardening (AG-40, branch `sr-AG-40-phase1-security-hardening`): random per-launch token when `AGENTICA_TOKEN` unset; `#token=` fragment bootstrap stripped via `history.replaceState`; `PathSandbox` `toRealPath()` containment + symlink tests; `POST /log/ticket` one-time tickets for the `log/stream` WebSocket (`?token=` removed); `AGENTICA_HOST` bind (default `127.0.0.1`); `_t=` URL leak removed. Done earlier: `rootPath` constrained by `AllowedRoots`.
- [ ] Implement `llm.summarize`, `llm.extract`, `llm.classify` tool bodies (Phase 2 Step 5 — currently stubs).
- [x] Add configurable `AGENTICA_HOST` bind address (Phase 1 cleanup — done with AG-40, default `127.0.0.1`).
- [ ] Begin Phase 6 Stage C: `files.write_markdown`, `files.markdown_to_docx`, `files.markdown_to_pdf` via LibreOffice headless.
- [ ] Phase 7 vision tools (`vision.describe`, `vision.extract_text`) — low cost now that the VLM provider path is proven.
- [ ] Add UI smoke tests for streamed agent events.
- [x] *(Landed, PR #8)* Include transcription-prompt hash in the Markdown cache key so prompt edits invalidate stale cached transcriptions automatically.
- [x] *(Landed)* Chart transcription gap: root cause was prompt-induced silent chart skipping, not VLM capability or resolution. `PageVisionTranscriber.defaultPrompt` now requires every visual to produce output (data table, description, or explicit marker); verified on Exhibit 10/11 of the Nifty whitepaper — all 24 yearly values extracted, eval answers flipped correct. Residual: per-value misreads (2015/2016 swap, Exhibit 17 date label) may warrant a validation pass later.
