# Agentica — Local AI Assistant Requirements & Architecture

## 1. Overview

This document defines the functional requirements, technical architecture, and key design decisions for building a local-first AI assistant application similar to Claude Cowork.

The application will:

* Run locally via a Scala backend that serves a browser UI
* Use local and cloud LLMs
* Operate on user-selected local folders
* Provide chat-based and agent-driven workflows
* Maintain persistent sessions (chat history + context)

---

## 2. Core Design Principles

* **Local-first**: Data remains on user machine unless explicitly sent to cloud APIs
* **Security-first**: All system actions are permission-gated
* **Modular architecture**: UI, orchestration, and execution layers separated
* **LLM-agnostic**: Support multiple providers (local + cloud)
* **Extensible tools framework**

---

## 3. High-Level Architecture

```text
[ Browser (any) — Vanilla HTML/CSS/JS, SSE client ]
          ↓  (HTTP + SSE on localhost, bearer-token auth)
[ Scala Backend (JVM fat-jar) ]
   ├── Static file server (serves ui/ folder)
   ├── Session Management (SQLite)
   ├── Agent Loop (custom, ~300 LOC)
   ├── Virtual Shell Runtime (tokenizer-based DSL)
   ├── Tool Execution Layer (typed, whitelisted)
   ├── File System Access (sandboxed to user-selected roots)
   ├── LLM Provider Abstraction (LLMProvider trait)
   └── Observability (structured logs, trace IDs, token/cost accounting)
          ↓
[ LLM Providers ]
   ├── Local (LM Studio / Ollama — OpenAI-compatible API)
   └── Cloud (OpenAI, Anthropic) — later phase
```

**Distribution model**: The backend fat-jar serves both the API and the `ui/` static files.
Users launch via `launch.bat` (Windows) or `launch.sh` (Linux/macOS), then open a browser.
No Tauri, no Electron, no OS-specific packaging required for v1.

---

## 4. Technology Stack

### Frontend

* Vanilla HTML, CSS, and JavaScript (no framework, no build step)
* Streaming via **Server-Sent Events (SSE)** using the browser's native `EventSource` / `fetch` + `ReadableStream`

**Rationale**: The UI surface is chat-centric and modest in scope. A vanilla stack avoids a JS toolchain (bundlers, transpilers, framework upgrades) and keeps the app footprint small. SSE is chosen over WebSockets because the stream is one-directional (server → client tokens), is trivially reconnectable, works over plain HTTP, and is natively supported by the browser without extra libraries.

### Desktop Layer

* **v1: Browser-based** — no native shell required. The Scala backend serves the `ui/` folder as static files. Users open `http://localhost:8080` in any browser.
* Distribution: a JVM fat-jar + `launch.bat` / `launch.sh`. Requires only a JDK on the user's machine.
* **Primary target for v1: Windows** (via `launch.bat`). Linux and macOS work identically via `launch.sh`.
* A JavaFX WebView "thin launcher" is the preferred future packaged mode: it should wrap the same browser UI rather than rewrite it.

### Backend

* Scala 3
* HTTP server — Li Haoyi's **Cask** (with hand-rolled SSE endpoints; Cask does not provide first-class SSE helpers, but chunked responses are straightforward)
* **SQLite** for persistence
* SQLite access via **ScalaSQL** (`com-lihaoyi/scalasql`) — aligns with the Li Haoyi toolchain already in use (Cask), gives typed queries without a heavyweight ORM
* **Concurrency model**: direct-style Scala on **JDK 21+ virtual threads (Loom)**. No `cats-effect` / `ZIO` monadic stack. Each request handler is plain blocking code on a virtual thread; this matches Cask's synchronous programming model and keeps the codebase approachable.

### Agent Engine

* **Custom agent loop written in Scala**. Phase 1 has a single-call streaming loop; Phase 2 expands it into the full plan→act→observe loop with tool dispatch — see §9.
* Google ADK was considered and **dropped for v1**. Rationale: ADK's value-add shrinks when the tool surface is a single `run()` command backed by a virtual shell (§10). ADK would drag in gRPC/Guava/Protobuf and constrain the loop to Google's abstractions for little benefit. A purpose-built loop is small, debuggable, and keeps the project dependency-light.

### LLM Integration

* **Local (current primary): LM Studio / OpenAI-compatible API** — used for the current development flow and compatible with locally hosted OpenAI-style `/v1/chat/completions` servers.
* **Local (also supported): Ollama** — useful for users who prefer Ollama's model management and local runtime.
* **Local (power-user): llama.cpp** — direct integration for users who want fine-grained control (custom quantization, non-Ollama models, lower overhead).
* **Cloud**: OpenAI / Anthropic APIs (later phase).
* All providers sit behind a single `LlmProvider` Scala trait so the agent loop and context manager are provider-agnostic.

### Build & Packaging

* **Maven** for the Scala backend. Maven's incremental compilation is adequate for a single-module JVM application, and the team is already comfortable with it; avoiding sbt/Mill keeps the build surface familiar.
* **Shaded fat-jar** for the current distribution model. The jar serves both the REST/SSE API and the static `ui/` assets.
* **JavaFX WebView launcher** is the preferred next packaging experiment. It should be a thin shell that loads the existing backend-served UI, preserving the browser-based development loop.
* **`jlink` + `jpackage`** remain future options for producing self-contained OS-native installers with a bundled runtime.
* **GraalVM native-image is explicitly NOT used** in v1. Rationale: the backend depends on Apache POI (heavy reflection) and the JVM ecosystem generally; native-image would require extensive reachability metadata and risks silent runtime failures.

---

## 4.1 Deployment Model

The v1 deployment model is browser-first:

* Run the Scala backend as a JVM process.
* The backend serves both the static UI and the REST/SSE API.
* Users open `http://localhost:<port>/?token=<token>` in a browser.
* `launch.bat` and `launch.sh` provide a convenient local startup path.

The preferred packaged-mode experiment is a JavaFX WebView thin launcher:

* The JavaFX shell opens a desktop window.
* It loads the same backend-served `ui/` over local HTTP.
* It must not duplicate session, chat, rendering, or backend logic.
* It can later provide native integrations such as a full-path folder picker bridge.

Native installers are deferred. `jlink`/`jpackage`, code signing, notarization, and update delivery should be revisited once the browser mode and JavaFX shell are stable.

### Data Storage Model

Application data must NOT be stored relative to the executable.

Instead, all persistent data (SQLite, sessions, cache, indexing artifacts) must reside in OS-standard application data directories:

* Windows: AppData (Roaming/Local)
* macOS: ~/Library/Application Support
* Linux: ~/.local/share

All components must resolve paths via a configurable BASE_DIR abstraction.

---

## 5. Functional Requirements

### 5.1 Chat & Interaction

* Chat interface with streaming responses
* Multi-session support
* Edit and regenerate responses
* Session auto-titling

### 5.2 Session Management

* Create, load, update, delete sessions
* Maintain message history
* Store tool execution logs
* Attach files to sessions

### 5.3 File System Integration

* User-selected folder access only
* Read/write/search files
* File indexing and chunking

### 5.4 LLM Integration

* Switch between local and cloud models
* Streaming responses
* Prompt management

### 5.5 Agent Capabilities

* Plan → act → observe loop
* Tool calling (structured via command interface)
* Multi-step task execution

### 5.6 Context Management

* Sliding window context
* Summarization of older messages
* Retrieval (RAG) from local data

---

## 6. Session Data Model

### Session
```json
{
  "id": "uuid",
  "title": "Analyze QFI data",
  "created_at": "...",
  "updated_at": "...",
  "model": "gpt-4 / llama3",
  "root_path": "/user/project-folder"
}
```

### Message
```json
{
  "id": "uuid",
  "session_id": "...",
  "role": "user | assistant | system",
  "content": "...",
  "timestamp": "...",
  "attachments": []
}
```

### Tool Execution
```json
{
  "id": "uuid",
  "session_id": "...",
  "tool": "read_file",
  "input": {},
  "output": {},
  "status": "success"
}
```

---

## 7. Backend Responsibilities (Scala)

* Session persistence (SQLite via ScalaSQL)
* Context management (sliding window, summarization, RAG) — design TBD, see §13
* Model routing (local vs cloud) via `LlmProvider` trait
* **Agent orchestration (Phase 1 single-call loop; Phase 2 plan→act→observe loop; see §9)**
* Virtual shell runtime (command parsing + execution)
* Tool execution with validation and permission gating
* File system access (sandboxed, no direct shell)
* LLM API integration (connectors + streaming)
* Resolve storage paths via OS-specific base directory (no relative executable storage)
* Observability: structured logs + trace IDs spanning UI → backend → LLM → tool
* Token and cost accounting per session

---

## 8. Local HTTP App Pattern

- Scala backend runs as the main local JVM application.
- It serves both the browser UI and the API from the same origin.
- Communication uses **HTTP + SSE on localhost** with bearer-token authentication.
- In browser-development mode, the user launches the backend directly and opens the browser manually.
- In future packaged mode, a JavaFX WebView thin launcher may start or embed the backend and load the same local URL.

### Local Transport Security

A bare local HTTP port is still reachable by other local processes, and may be reachable on the network if bound to all interfaces. To mitigate:

- The bind host must be configurable. Browser development on WSL may use `0.0.0.0`; packaged desktop mode should prefer `127.0.0.1`.
- Each launch should use a bearer token supplied through environment variables or generated by the launcher.
- Every API/SSE request from the UI must carry this token in an `Authorization: Bearer <token>` header. Requests without the token are rejected with `401`.
- The token should not be written to disk.

### Benefits
- Clean separation between browser UI, HTTP API, agent orchestration, and tool execution
- Fast browser refresh loop for UI development
- Straightforward packaged path via a thin JavaFX WebView launcher without rewriting the UI

---

## 9. Agent Loop

The system uses a **custom Scala agent loop** rather than a third-party framework.

### Rationale

- The exposed tool surface is deliberately minimal (provider-native function calls dispatched to the virtual shell — see §10 and `agent_loop_runtime.md` §3.5). A general-purpose framework adds abstraction layers with little payoff at this scope.
- A hand-written loop of ~300 LOC is small enough to read, debug, and evolve as prompting/tooling research progresses.
- Avoids pulling in heavy transitive dependencies (gRPC, Guava, Protobuf) that Google ADK would introduce.
- Keeps the project aligned with the local-first, dependency-light design ethos.

> **Status:** Phase 1 implements a single streaming LLM turn so the UI, persistence, observability, and SSE pipeline are exercised. **Phase 2 is fully implemented** — multi-iteration plan→act→observe loop, virtual shell dispatch, `files_*` / `memory_*` tools, permission model, context management, system prompt, and debug log viewer. See `agent_loop_runtime.md` for the complete technical spec. **Phase 2.5** adds agent turn trajectory persistence, collapsible step rendering in the UI, session title auto-generation, message action buttons (copy, restart, token stats), and the per-turn token stats panel.

### Responsibilities of the Agent Loop

- Orchestrate the plan → act → observe cycle
- Assemble the LLM prompt (system prompt + context window + latest user turn + tool-result turns)
- Invoke the LLM via the `LlmProvider` trait (streaming)
- Parse tool-call output from the model
- Dispatch tool calls through the virtual shell runtime (§10)
- Feed tool outputs back into the next iteration
- Decide termination (final answer, max-iterations, cancellation, error)
- Emit streaming tokens and structured events (tool-call-start, tool-call-result, iteration-boundary) to the UI over SSE

### Responsibilities Outside the Agent Loop

- Context management (sliding window, summarization, RAG) — owned by a separate `ContextManager`
- Model routing (local vs cloud, fallback strategies) — owned by `LlmProvider` implementations
- Security enforcement for tool execution — owned by the tool engine (§10, §12)
- Persistence — owned by the session store

### Integration Pattern

```text
UI → Scala backend → ContextManager.assemble()
   → AgentLoop.run(prompt, tools)
      → LlmProvider.stream(prompt)  [tokens streamed to UI via SSE]
      → Loop parses model output → tool calls
         → VirtualShell.execute(command) → typed result
      → Loop re-prompts with tool result until terminal condition
   → Persist final state + stream completion event to UI
```

### Pluggability

Although ADK is dropped for v1, the loop should live behind an `AgentEngine` trait so an alternative implementation (ADK, LangChain4j, etc.) can be swapped in later without touching the rest of the backend.

---

## 10. Virtual Shell Runtime (Core Design)

Inspired by emerging agent design patterns, the system implements a **virtual shell abstraction** where commands retain a compact internal namespace and controlled execution semantics. Models invoke those commands through provider-native structured function calls rather than command-like free text.

### Design Goals
- Align with LLM training (CLI-style interaction)  
- Avoid unsafe shell execution  
- Enable composability and discoverability  

### Key Concept

> The agent *feels* like it is executing shell commands, but actually invokes safe, typed Scala tools.

### Architecture (Two-Layer Model)

The runtime is split into two cleanly separated layers. This is a deliberate borrowing from the Manus / agent-clip design: keeping raw execution semantics clean while shaping the agent-facing output for cognition and token efficiency.

```text
[ Agent Loop (custom Scala, §9) ]
     ↓  native function name + JSON arguments
[ Command Registry ]
     ↓  Single-Command AST
[ Execution Layer ] — typed Scala tool, deterministic, returns structured value
     ↓  raw structured result
[ Presentation Layer ] — truncates, summarizes, adds metadata + recovery hints
     ↓  AgentResponse envelope (text)
[ Returned to Agent ]
```

**Execution Layer** properties:
- Pure Scala, typed inputs and outputs
- No formatting concerns
- Independently unit-testable
- Identical semantics whether invoked from agent, integration test, or REPL

**Presentation Layer** properties:
- Converts the typed result into the AgentResponse envelope (see below)
- Enforces token budgets (truncates large bodies, replaces binary with placeholders like `<binary 12KB image/png>`)
- Adds metadata, recovery hints, and "try this next" suggestions on errors
- Owns *all* string formatting the agent sees

Rationale: agent-UX (terse, parseable, recoverable) and tool semantics (correct, typed) evolve on different schedules. Splitting them prevents formatting concerns from leaking into core logic.

*(Pipelines and a multi-stage Execution Planner were considered but dropped for v1 — see "Command Language" below.)*

### Command Interface

Each registered command is exposed as a native function generated from the same schema used for validation and help:

```text
files_read({"path":"foo.txt"})
```

The canonical name is `files_read` across the provider wire, registry, help, events, persistence, and evaluation output. Family (`files`) and verb (`read`) remain structured metadata. A separate `commit(...)` tool remains **deferred** (see "Future: Typed Commits at Transactional Edges" below).

### Canonical Tool Identifiers

A constrained CLI-like syntax (not full bash). Commands are namespaced by **action family** (see next subsection):

```text
files_read path=foo.txt
files_search query="revenue" path=reports/
llm_summarize text="..."
files_write path=out.txt content="..."
```

**Pipelines are NOT supported in v1.** The agent issues successive `run()` calls and the loop carries intermediate values across iterations as part of the conversation.

Rationale: piping between tools forces a common intermediate representation (text vs structured values), which causes lossy conversions (e.g., Apache POI cell objects stringified into a `summarize` stage). Requiring explicit steps keeps each tool's I/O type clean and defers the pipeline/typed-value design to a later revision_

**Output-capture variables (`$last`, `$1`, `$2`, ...) remain deferred beyond Phase 2.** Phase 2 implemented a more focused solution for the primary use case — large-output handling — via the **`$scratch/<path>` ref system** (`SessionScratchpad`):

- When a tool output exceeds the 15,000-char body budget, the full content is stored in an in-memory session-scoped cache keyed by source path, and the presentation layer returns a `$scratch/<path>` reference instead of the content.
- The executor performs a **substitution pass** between tokenising and dispatching: any arg value containing a `$scratch/<path>` ref is resolved to the full content before the tool executes. The agent emits the literal ref token; the file contents never travel through the conversation.
- Entries are path-keyed and stable within a session. Staleness is checked via `lastModifiedTime` comparison; the LRU cache holds up to 20 entries.
- Token savings are automatic — the agent does not need to learn any new syntax beyond referencing the `$scratch/` path it received in a prior tool result.

Example with scratchpad:

```text
files_read({"path":"big_report.txt"})
   → ─ stored: $scratch/big_report.txt   [content in SessionScratchpad, not in context]

llm_summarize({"text":"$scratch/big_report.txt"})
   → [$scratch/... resolved by substitution pass; full content passed directly to LLM]
```

General-purpose `$last`/`$1` named output-capture slots remain deferred. They would add value for chaining structured typed values across tool calls but the scratchpad covers the dominant real-world case (large file content). See `agent_loop_runtime.md` §4.6 for the full scratchpad specification.

### Action Families

Tools are organized into a small number of **action families** rather than a flat catalog. This is the single highest-leverage decision for keeping the system prompt small and the agent's choice surface manageable as the tool set grows.

| Family | v1 verbs | Later |
|---|---|---|
| `files` | `read`, `write`, `search`, `list`, `stat` | `move`, `delete` (typed-commit) |
| `memory` | `get`, `set`, `list` | `forget`, vector-search |
| `doc` | `word.read`, `word.append`, `ppt.read`, `ppt.add_slide` (Phase 3) | `excel.*` (deferred, see §11.1) |
| `llm` | `summarize`, `extract`, `classify` | |
| `web` | (deferred) | `fetch`, `search` |

Design rules:
- 5–8 well-named families is the target ceiling. Resist creating a new family for one-off operations.
- Verb naming is consistent across families (`read`, `write`, `list`, `search` mean the same shape of thing everywhere).
- Every command schema lives in a single Scala registry; the dispatch table, help text, and JSON schemas (for replay tests) are generated from it. No drift.

Rationale: this directly addresses the "40 overlapping tools" sprawl pattern observed in production agent systems and quoted in the references (§20). Compression into reusable verbs is the core value of the command-layer architecture.

### Command Parsing

- Convert text → single-command AST (no pipelines).
- Implemented using a **hand-written tokenizer with quoted-string handling** (no parser combinators).
- Rationale: the grammar is trivially regular (command name + `key=value` args with quoted strings). A tokenizer is smaller, faster, and easier to evolve than a parser-combinator-based implementation.

### Tool Execution Model

- Each command maps to a typed tool in the execution layer.
- No shell execution or subprocess calls (except sealed external tools, e.g., `soffice` — see §11.4).
- One native function call = one tool execution. Multi-step workflows are achieved by the agent loop issuing successive calls (e.g., `files_read` → `llm_summarize` → `files_write` as three separate iterations), not by chaining inside a single command.
- Every tool resolves `path=` arguments against the session's `root_path` (§6) and rejects any path that escapes it. This is a stated invariant of every file-touching tool, not per-tool boilerplate.

Example (three successive agent iterations):

```text
files_read({"path":"foo.txt"})
llm_summarize({"text":"...contents from previous step..."})
files_write({"path":"out.txt","content":"...summary..."})
```

### AgentResponse Envelope

Every command result — success or error — is rendered by the presentation layer in a fixed, parseable shape. This gives the agent a stable target to reason against and keeps token cost predictable.

**Success:**

```text
$ files_read path=foo.txt
ok
─ size: 1.2 KB · lines: 47 · truncated: false
─────
<body>
```

**Error:**

```text
$ files_read path=foo.txt
error: not_found
─ hint: did you mean data/foo.txt? (3 candidates)
─ try: files_search query=foo
```

**Long-running progress (streamed over SSE between start and final):**

```text
─ progress: 23% · indexed 230/1000 files
```

Properties:
- Line 1: command echo (always).
- Line 2: status — `ok` or `error: <code>` from a closed code set.
- Metadata lines prefixed with `─`.
- Body separated by `─────` when present.
- Errors always carry at least one `hint` and at least one `try` suggestion.
- Binary or oversized content is replaced inline with placeholders, never inlined as bytes.

Rationale: a consistent envelope is the agent's UI. It enables deterministic recovery prompts, reliable parsing in replay tests, and bounded token cost.

### Security Properties

- Strict tool whitelist  
- No arbitrary command execution  
- Path sandboxing enforced  
- No escape hatch to system shell  

### CLI Illusion Layer

To improve agent effectiveness without bloating the system prompt:

- **On-demand `help`, not static `--help` everywhere.** The system prompt contains only a *command index* (one line per family) plus the AgentResponse envelope spec. The agent calls `help <command>` to retrieve the full argument schema and examples for any specific command. `help` output is itself in the AgentResponse envelope — uniformly parseable.
- Rich error messages with `hint` + `try` suggestions (see envelope above).
- Status codes from a closed set (`ok`, `not_found`, `permission_denied`, `invalid_args`, `cancelled`, `internal_error`, ...).

Rationale: static help text for every command would balloon the system prompt and is rarely needed for the common operations. Lazy retrieval keeps the static prompt small while preserving discoverability.

### Future: Typed Commits at Transactional Edges (Deferred)

The production pattern recommended in the references (§20) is a **hybrid**: keep the command-layer for reasoning and exploration, but require typed function-calls for sensitive commits (destructive writes, paid cloud LLM calls, sealed external tools, future payments / network writes).

The planned mechanism is a second tool alongside `run()`:

```text
commit(action="files_write", path="...", content="...", reason="...")
```

`commit()` would differ from `run()` in three ways: mandatory permission-scope check (§12.6), full `reason` text logged for audit, and a strictly typed (not presentation-fuzzed) result. **Deferred from v1**; v1 enforces the same gates inline within `run()` for sensitive commands. Reintroduce `commit()` when the cloud-LLM and broader-mutation surfaces arrive.

### Key Insight

> A deterministic execution system presented as a CLI-like interface maximizes both safety and LLM effectiveness.

## 11. Office Document Processing (Word, PowerPoint)

The system will support reading, writing, and updating Microsoft Office documents through **safe, native tools implemented in Scala/JVM**, avoiding arbitrary Python or shell execution.

### Design Principles

- No direct shell or arbitrary script execution
- All operations exposed as **typed tools**
- Prefer JVM-native libraries for determinism and safety
- External binaries (if required) must be wrapped as **sealed tools**

### Apache POI Caveats (applies to all Office tools below)

- POI uses significant memory for large `.xlsx` / `.docx` files. Reads of large workbooks should use the **XSSF event (SAX) API**; writes of large workbooks should use **SXSSF** streaming.
- POI's `.doc`/`.xls` (binary, pre-2007) support is lossy for round-trip edits. v1 targets only the Office Open XML formats (`.docx`, `.pptx`, `.xlsx`).
- Chart and embedded-object support is partial; complex documents may lose fidelity on write.
- POI is heavily reflective — this is another reason the JVM runtime is preferred over GraalVM native-image (§4).

---

### 11.1 Excel Processing — DEFERRED

**Excel support is explicitly dropped from v1.**

Rationale: Excel is the richest of the three formats (formulas, multiple data types per cell, ranges, formatting, pivot tables). Exposing it safely to an agent requires careful design of the tool surface — in particular, avoiding mini-languages embedded in tool arguments (e.g., `operation="add column total = a + b"`) that would re-introduce the very eval-on-LLM-output risk the architecture is built to prevent. Excel tooling will be designed properly in a later revision_

---

### 11.2 Word Processing

**Library**: Apache POI (XWPF)

Capabilities:
- Read `.docx`  
- Append paragraphs  
- Replace text  
- Basic formatting  

#### Example Tool Commands

```text
word_read path=doc.docx
word_append_paragraph path=doc.docx text="Summary..."
word_replace_text path=doc.docx find="foo" replace="bar"
```

---

### 11.3 PowerPoint Processing

**Library**: Apache POI (XSLF)

Capabilities:
- Read slides  
- Extract text  
- Create slides  
- Basic layout manipulation  

#### Example Tool Commands

```text
ppt_read path=deck.pptx
ppt_add_slide path=deck.pptx title="Summary" content="..."
```

---

### 11.4 Slide/Image Conversion

Some operations (e.g., PPT → images) require external tools.

#### Approach

- Use LibreOffice (`soffice`) in headless mode
- Wrap it as a **sealed internal tool**

#### Operational Constraints for `soffice`

- `soffice` is **not thread-safe** and a single user-profile directory cannot be shared across concurrent invocations. The tool wrapper MUST either serialize invocations via a mutex or pass a unique `-env:UserInstallation=file:///<tmp>/<uuid>` per call.
- Process timeouts must be enforced; `soffice` can hang on malformed inputs.
- stdout/stderr must be captured and surfaced through a structured error payload (error taxonomy to be designed later) rather than discarded.

#### Example Tool Command

```text
ppt_to_images path=deck.pptx
```

#### Constraints

- No arbitrary command execution  
- Fixed command templates only  
- Strict path validation  
- Sanitized outputs  

---

### 11.5 Tool Design Pattern

All Office operations follow the same abstraction:

```scala
trait Tool[I, O] {
  def validate(input: I): ValidatedInput
  def execute(input: ValidatedInput): O
  def render(output: O): String
}
```

Example:

```text
ExcelWrite(path, sheet, row, col, value)
```

---

### 11.6 Intent-Level Abstractions (Future)

Higher-level intent commands (e.g., "add a derived column") are **deferred**. Any such command must be expressed as a properly parsed + validated sub-DSL, not as a free-form string argument evaluated at runtime — otherwise it re-introduces the eval-on-LLM-output hazard the architecture exists to prevent.

---

### 11.7 Performance Considerations

- Large file handling (streaming / chunking)  
- Partial reads (range-based)  
- Caching frequently accessed data  
- Limits on rows/columns processed per request  

---

### 11.8 Security Model

- No Python execution  
- No arbitrary shell access  
- All operations mapped to whitelisted tools  
- Path sandboxing enforced  
- External binaries wrapped with strict validation  

---

## 12. Security & Sandboxing

### 12.1 UI-Level Permissions
- Explicit user approval for:
  - Folder access  
  - File modifications  
  - Tool execution  

### 12.2 UI / Launcher Restrictions
- Browser mode cannot expose absolute filesystem paths through the web folder picker; users can paste or edit the selected root path manually.
- A future JavaFX WebView launcher may provide a native folder picker bridge that returns full local paths to the existing web UI.
- The UI must not execute shell commands directly; all local effects flow through authenticated backend APIs and whitelisted tools.

### 12.3 Backend Sandbox
- Strict tool abstraction (no arbitrary commands)
- Path validation (prevent traversal)
- Tool permission checks
- Enforce separation between application data directory and user-selected workspace directories

### 12.4 OS-Level Isolation (Future)
- Linux: bubblewrap / namespaces  
- macOS: sandboxing / restricted execution  
- Windows: AppContainer / restricted tokens  

### 12.5 LLM Guardrails
- Treat file content as untrusted
- Validate all tool actions
- Never execute raw LLM output

### 12.6 Tool Permission Model

- Permissions are granted as **scopes**: `(tool-set, path-prefix, TTL)` tuples persisted in SQLite and scoped to a session or globally.
- The UI prompts the user on first use of a sensitive tool/path and offers: *deny*, *allow once*, *allow for this session*, *allow always for this path*.
- Every tool invocation checks the scope store before executing; denied calls return a structured permission-denied error to the agent so it can adapt.
- Rationale: per-call prompting is UX death for agent apps; unconstrained "allow all" is unsafe. Scoped grants are the pragmatic middle ground.

### 12.7 Secrets Storage

- API keys for cloud providers (OpenAI, Anthropic) and any other secrets MUST be stored in the **OS-native keychain**:
  - Windows: Credential Manager
  - macOS: Keychain
  - Linux: libsecret / Secret Service API
- Access should be brokered by the backend or future desktop launcher integration; secrets must not be persisted to SQLite or ordinary files.
- **Implementation note (AG-33)**: Provider keys resolve env → OS keychain → `settings.json` fallback; writes prefer the keychain and fall back to an owner-only `0600` settings file with visible source/warning when the keychain is unavailable. Keys are never returned by `GET /settings`.

---

## 13. Context Management Strategy

- Sliding window (recent messages)  
- Summarization for older context  
- Retrieval-based augmentation (RAG)  

### Key Responsibilities
- Prevent context overflow  
- Maintain relevance of prompts  
- Optimize token usage  

---

## 14. Tool Execution Model

### Design
- Strongly typed tool interface  
- Whitelisted tools only  
- No arbitrary execution  

### Tool Surface

Tools are organized into **action families** rather than a flat catalog. See §10 → "Action Families" for the v1 list and naming rules.

All tool implementations follow the two-layer model from §10 (clean execution layer + presentation layer producing the AgentResponse envelope). Help text, dispatch table, and replay-test schemas are generated from a single command registry to avoid drift.

*(Excel tools deferred — see §11.1.)*

---

## 15. Streaming Architecture

1. UI sends request (`POST /sessions/{id}/messages`) and opens an SSE subscription (`GET /sessions/{id}/stream`) carrying the bearer token.
2. Backend assembles context.
3. Custom agent loop is invoked (§9).
4. LLM response is streamed token-by-token from `LlmProvider`.
5. Tokens and structured events (tool-call-start, tool-call-result, iteration-boundary, final) are forwarded to the UI as SSE events in real time.
6. Final response is persisted to the session store after the stream closes.

### Cancellation Protocol

- UI cancels via `DELETE /runs/{runId}` on the backend.
- The backend aborts the in-flight LLM HTTP call, raises a cooperative cancel flag observed by the tool engine, and emits a `cancelled` SSE event.
- Any partial output is persisted with `status: cancelled`, preserving replay fidelity.

### Notes
- Support partial rendering in UI
- Ensure final consistency before persistence (final DB write happens after the stream closes, not per-token)

---

## 15a. Observability

- **Structured logs** (JSON lines) with a shared `traceId` propagated across UI → backend → LLM calls → tool invocations, enabling end-to-end reconstruction of a single user turn.
- **Debug log viewer**: a dedicated log viewer window (opened via a "Debug log" button in the main UI header) that tails `agentica.log` in real time via a `GET /log/stream` **WebSocket** endpoint. Replays the last 200 lines on connect, then streams live. Supports client-side substring filtering and pause-scroll. *(Upgraded from SSE to WebSocket in Phase 2 to enable clean connection lifecycle events — see `agent_loop_runtime.md` §9.1.)*
- **Agent turn trajectory capture** *(Phase 2.5)*: every agent run's full reasoning trace — intermediate LLM thinking steps and tool call steps — is persisted to SQLite (`agent_turns` table, `steps` column as JSON). Exposed via `GET /sessions/:id/agent-turns`. Rendered in the UI as a collapsible **Steps** block above each assistant bubble: expandable per-iteration sections showing thinking text and clickable tool chips with result panels. Available on history reload and during live runs.
- **Message action buttons** *(Phase 2.5)*: each message has a right-aligned actions bar — copy icon (user: plain text; assistant: both HTML and plain text written simultaneously to the clipboard so Word pastes formatted and Notepad pastes plain), restart icon on user messages (truncates history from that point), chart icon on assistant messages (toggles per-turn token stats — see §15b).
- Log output paths follow the OS data-directory conventions (§4.1) and rotate on size.

## 15b. Token & Cost Accounting

- Every LLM call records: provider, model, prompt tokens, completion tokens, latency, and (for cloud providers) computed cost using a maintained price table. Stored in the `token_usage` SQLite table; exposed via `GET /sessions/:id/token-usage`.
- **Per-turn stats panel** *(Phase 2.5)*: each assistant message has a chart icon button that toggles an inline stats panel showing **Tokens In**, **Tokens Out**, **Total Time** (seconds), and **Turns** (number of LLM calls in the run). Stats are aggregated from `token_usage` records grouped by `traceId`. On history reload, fetched in parallel with messages and agent turns. On live runs, fetched asynchronously after `onFinal` fires.
- Aggregates per session are available via `GET /sessions/:id/token-usage`.
- Rationale: cost/token visibility is essential once cloud providers arrive; instrumenting it from v1 avoids retrofitting.

## 15c. Testing Strategy

- **Unit tests**: execution-layer tool implementations, presentation-layer envelope rendering, DSL tokenizer, context manager, `LlmProvider` adapters (against recorded fixtures). Execution and presentation layers are tested independently.
- **Agent-loop replay tests**: record real LLM interactions once, replay deterministically against fixtures. Ensures prompt/tool changes can be reviewed via diffs on expected traces.
- **Integration tests**: spin up the backend, hit it over HTTP+SSE with a test bearer token, run end-to-end scenarios against a mock `LlmProvider`.
- **UI smoke tests**: basic DOM-level checks that SSE events render correctly; JavaFX WebView smoke tests are added once the thin launcher exists.

### Golden Scenarios Catalog

A checked-in directory of `scenarios/*.yaml` files, each describing: starting workspace state, user prompt, success criteria. Run on every prompt or tool change against recorded LLM traces. Per-scenario metrics persisted in SQLite over time:

- Task completion (boolean against success criteria)
- Tool calls per successful run
- Retries / error-recovery count
- Total tokens (prompt + completion)
- Wall-clock latency

Rationale: the references (§20) repeatedly note that long-horizon completion — not single tool-call validity — is the metric that matters for agent systems. A persisted golden-scenario suite is the only way to know whether prompt/tool changes are net-positive.

---

## 16. Future Enhancements

- Multi-agent workflows  
- Cross-session memory  
- Cloud sync  
- Plugin/tool ecosystem  
- Advanced permission policies  
- Voice input/output  
- Real-time collaboration  

---

## 17. Key Design Decisions Summary

| Area | Decision |
|------|--------|
| UI | Vanilla HTML/CSS/JS, SSE transport |
| Desktop Framework | Browser-first v1; JavaFX WebView thin launcher planned for packaged mode |
| Backend | Scala 3 local JVM app, Cask HTTP server |
| Concurrency | Direct-style + JDK 21 virtual threads (Loom) |
| Communication | HTTP + SSE on localhost, bearer-token auth |
| Agent Engine | Custom Scala loop: Phase 1 single-call streaming; **Phase 2 plan→act→observe fully implemented**; ADK dropped |
| Execution Model | Virtual shell, two-layer (execution + presentation), action families, AgentResponse envelope; no pipelines; `commit()` deferred; `$scratch/<path>` scratchpad replaces `$last`/`$1` capture vars for large-output handling |
| DSL Parser | Hand-written tokenizer |
| Storage | SQLite via JDBC; `sessions`, `messages`, `token_usage`, `tool_runs`, `agent_turns`, `memory_entries`, `permission_grants` tables |
| LLM Support | Local: LM Studio/OpenAI-compatible primary + Ollama supported; llama.cpp/cloud later |
| Office Handling | Apache POI (Word, PowerPoint); **Excel deferred** |
| Security | Multi-layer sandboxing + scoped permission grants (`Once`/`ForSession`/`Always`) + OS keychain (cloud phase) |
| Build | Maven |
| Packaging | Shaded fat-jar + optional `-Pdist` minimal custom JRE; JavaFX WebView launcher next; `jpackage` deferred |
| Updates | Deferred until packaged mode stabilizes |
| Observability | Structured logs, trace IDs, token/cost accounting; **debug log viewer** (`GET /log/stream` WebSocket + `log-viewer.html`); **agent turn trajectory** (steps persisted to SQLite, rendered as collapsible steps block); **per-turn token stats panel** (chart icon, Tokens In/Out, Total Time, Turns) |
| Clipboard | Assistant messages write both `text/html` and `text/plain` to the clipboard simultaneously — rich-text apps (Word) use HTML; plain-text apps (Notepad) use plain text |

---

## 18. Key Insight

> Sandbox the *effects* of the LLM, not the LLM itself.  

> Deterministic execution + probabilistic reasoning = safe and powerful agents  

---

## 19. Implementation Phases

### Phase 1 *(Complete)*
- Basic chat UI (vanilla HTML/CSS/JS, SSE)
- Scala backend serving browser UI + API with bearer-token auth
- SQLite session storage
- Local LLM integration (LM Studio / OpenAI-compatible API; Ollama also supported)
- Shaded fat-jar and launch scripts (`launch.bat`, `launch.sh`)
- Structured logging + token/cost accounting scaffolding

### Phase 1.5 *(Complete)*
- JavaFX WebView thin launcher that loads the existing backend-served UI
- Validated WebView compatibility with chat, SSE, modals, scrolling, and log viewer window
- Optional native folder-picker bridge for packaged mode
- Per-OS packaging exploration deferred until Phase 5

### Phase 2 *(Complete)*
- Full plan→act→observe agent loop with native `tool_calls` dispatch (`ToolCallParser` from the initial text protocol has since been removed), cancellation, and `maxAgentLoopIterations` cap — see `agent_loop_runtime.md` §3
- Context management: token-budget-aware sliding window, newest-first truncation, system prompt with `{{TOOL_INDEX}}` / `{{ROOT_PATH}}` / `{{TODAY}}` substitution
- Virtual shell runtime: `Tokenizer`, `CommandRegistry`, `VirtualShell`, `Presentation` layer (15,000-char body budget, `$scratch/<path>` scratchpad for overflow)
- Action families implemented: `files_*` (`read`, `write`, `list`, `search`, `stat`), `memory_*` (`get`, `set`, `list`). `llm_*` (`summarize`, `extract`, `classify`) remain stubs — Phase 2 Step 5 incomplete
- Scoped permission model (`Once`/`ForSession`/`Always`) + UI modal for `files_write`
- Debug log viewer: `GET /log/stream` WebSocket endpoint + `log-viewer.html` + "Debug log" button
- Golden scenarios catalog: 8 scenarios with `JSONFileLLMProvider` replay; full integration test suite

### Phase 2.5 *(Complete)*
- Agent turn trajectory persistence: `AgentTurnStore`, `agent_turns` SQLite table, `thinking` + `tool_call` steps serialised as JSON column
- Collapsible **Steps** block in the UI above each assistant bubble, rendered live and on history reload
- Session title auto-generation from the first completed turn; manual rename via header click and sidebar double-click
- Message action buttons: **copy** (HTML + plain text simultaneously to clipboard), **restart** (truncates conversation from a user message), **token stats** chart icon (toggles per-turn **Tokens In / Tokens Out / Total Time / Turns** panel)
- SVG icon set with proper `xmlns` attribute, served via `/icons/:file` route with `image/svg+xml` MIME type

### Phase 3
- Office document tools (Word, PowerPoint via POI; Pandoc markdown-first approach; LibreOffice sealed wrapper)
- llama.cpp provider as power-user option
- Cloud LLM providers (OpenAI, Anthropic) + OS-keychain secrets
- Browser tools (`browser_open`, `browser_select` via Playwright)
- Native packaging + signing/notarization exploration after JavaFX launcher stabilizes

### Phase 4
- Vision tools (`vision_describe`, `vision_extract_text` via multimodal LLM)
- Audio transcription (`audio_transcribe` via Whisper CLI)
- RAG (file indexing + retrieval)

### Phase 5
- Excel tool surface (properly designed — see §11.1)
- Advanced workflows, context summarization on truncation
- OS-level sandboxing
- Plugin ecosystem
- Multi-agent orchestration
- Full packaging (`jlink`/`jpackage`), Linux/Windows/macOS installers

---

## 20. References & Inspiration

- Reddit discussion on agent architecture and command-based interfaces:  
  https://www.reddit.com/r/LocalLLaMA/comments/1rrisqn/i_was_backend_lead_at_manus_after_building_agents/

- Surviving mirror of the Manus backend-lead post:
  https://gist.github.com/thoroc/973bef1770387e1986876ab6c6d20947

- Command-layer vs function-calling discussion:  
  https://cloudai.pt/the-post-function-calling-ai-stack-why-more-agent-builders-are-turning-to-command-layers/

- Unix philosophy (conceptual inspiration):  
  https://en.wikipedia.org/wiki/Unix_philosophy  

---

**End of Document**