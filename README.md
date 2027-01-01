# Agentica — Personal & Business AI Assistant

**Agentica** is an autonomous, privacy-first personal AI agent designed to empower your daily personal and professional life. Rather than a software coding bot, Agentica acts as a trusted personal assistant, investment analyst, researcher, and executive partner. It operates locally or with hosted models, grounded in your local documents, communications, and real-time web intelligence.

---

## Core Mission & Key Use Cases

Agentica is built to assist with cognitive, analytical, and workflow-heavy tasks across personal and business domains:

### Business & Investment Analysis
- **Financial & Due Diligence Research:** Ingest and synthesize annual reports (10-Ks, 10-Qs), CIMs (Confidential Information Memorandums), earnings call transcripts, and balance sheets.
- **Decision Support:** Evaluate unit economics, revenue sustainability, margin expansion, valuation multiples, and competitive dynamics (see [`examples/targetco-financials`](examples/targetco-financials/README.md)).
- **Document Authoring & Reporting:** Read, extract, summarize, and generate structured Word documents (`.docx`), PowerPoint presentations (`.pptx`), PDF briefings, and image transcriptions.

### Personal & Market Research
- **In-Depth Product & Market Research:** Compare products, analyze pricing, aggregate customer feedback, and evaluate options across the web without tracking or commercial bias.
- **Information Grounding:** Conduct multi-source web searches (Google/SerpApi, Brave, Tavily, You.com, DuckDuckGo), restrict results to authoritative domains, and fetch the underlying pages for citations and verifiable references.

### Communication & Workflow Intelligence
- **Email Scanning & Prioritization:** Parse incoming communications to separate urgent action items from noise, summarize lengthy threads, and identify key commitments.
- **Proactive Memory & Follow-Ups:** Maintain long-term session memory to track tasks, recall preferences, and remind you of deadlines or follow-ups mentioned in messages and documents.
- **Action-Oriented Workflows:** Plan and execute multi-step tasks autonomously with user permission boundaries.

---

## Running Agentica

The UI is served by the backend. On Windows and macOS the launcher starts the backend and opens the UI in a JavaFX desktop window; Linux/WSL development can still use a browser.

### Quick start (Linux / WSL browser development)
For development, run directly from the compiled classes:
```bash
AGENTICA_PORT=8080 LLM_BASE_URL=http://172.23.64.1:1234 LLM_MODEL=google/gemma-4-12b-qat mvn compile exec:exec
```

When `AGENTICA_TOKEN` is unset, the backend generates a random per-launch bearer token and prints it to stderr — open `http://localhost:8080/#token=<token>` (or just open the URL and paste the token at the prompt).

The backend's own default port is `11211`; the examples below explicitly set `AGENTICA_PORT=8080` for convenience.

For a browser-mode packaged run on Linux/WSL using the system JDK:
```bash
cd backend && mvn package -DskipTests
cd ..
chmod +x launch.sh
./launch.sh
# Open the http://localhost:8080/#token=... URL printed by the script
```

### Release build: bundled custom JRE

Use `-Pdist` only when producing a self-contained distribution for machines
without a JDK. It runs `backend/bin/genCustomJRE`, which uses `jdeps` + `jlink`
to create `backend/target/customjre`; the launcher then prefers that runtime
over system `java`. Use the matching JavaFX platform profile (`-Pdesktop-win`,
`-Pdesktop-mac`, `-Pdesktop-mac-arm`) or `-Djavafx.platform=win|mac|mac-aarch64`.

```bash
cd backend && mvn package -DskipTests -Pdist -Pdesktop-mac
```

To add modules that `jdeps` cannot see, set `CUSTOM_JRE_EXTRA_MODULES`, e.g.
`CUSTOM_JRE_EXTRA_MODULES=jdk.crypto.ec`.

### Building a distributable release

`backend/bin/buildRelease` runs the `-Pdist` build on macOS/Linux and assembles
a versioned zip under `backend/target/agentica-<version>-<platform>.zip`
containing the fat jar, bundled custom JRE, launchers, and UI assets —
everything a recipient needs on a machine with no Java installed:

```bash
backend/bin/buildRelease
```

On Windows use the PowerShell equivalent:

```powershell
pwsh -File backend/bin/buildRelease.ps1 -JavaFxPlatform win
```

Both scripts produce platform zips such as
`agentica-<version>-windows-x64.zip`, `agentica-<version>-macos-arm64.zip`, and
`agentica-<version>-macos-x64.zip`. The GitHub Actions workflow
`.github/workflows/release-desktop.yml` builds these on native Windows/macOS
runners (manual dispatch or `v*` tags).

The script prints the JVM version baked into the bundle and warns when it does
not match the build machine's JDK. Each zip also carries a `BUILD-INFO.txt`
recording the build date and bundled JVM version.

**Security cadence — read before shipping.** The bundled JRE is frozen at build
time: it never receives OS security updates, which makes the build machine's JDK
the only source of runtime patches for recipients. OpenJDK critical patch
updates ship on the third Tuesday of January, April, July and October (see
https://openjdk.org/groups/vulnerability/advisories/). Rebuild releases on a
patched JDK after each CPU, and promptly after any high-severity out-of-band
advisory. Never ship a bundle whose JVM predates the latest CPU.

For anything you run yourself, prefer the normal packaged run on system Java —
the OS keeps that runtime patched automatically.

### Quick start (Windows)

Requires JDK 25 on `PATH` (or a bundled release zip).

```bat
cd backend
mvn package -DskipTests
cd ..
launch.bat
```

`launch.bat` starts the backend as a child process and opens the Agentica window
in a JavaFX WebView. It picks a fresh random local port and bearer token each
launch and prints the effective URL to the console:

```text
Agentica backend ready: http://127.0.0.1:<port>/#token=<token>
```

Use `backend\bin\buildRelease.ps1` when preparing a bundled Windows release.

### Quick start (macOS)

Requires JDK 25 on `PATH` (or a bundled release zip).

```bash
cd backend && mvn package -DskipTests
cd ..
./launch.command
```

`launch.command` is double-clickable in Finder and starts the backend plus the
JavaFX Agentica window. Like Windows, it chooses a random local port and token
each launch and prints the ready URL to the terminal. `launch.sh` remains the
browser-mode launcher for Linux/WSL development.

### Choosing a local model

Agentica works with any OpenAI-compatible server. Two local models are validated against its document-Q&A workload — start with one and bring in the second only when the first falls short:

- **Start with `google/gemma-4-12b-qat`** — a good default for document Q&A, evidence lookup, and grounded summaries. In eval runs it answered every question with the fewest tool calls.
- **Try `qwen3.5-9b-mtp`** when interactive speed or batch throughput matters — MTP speculative decoding roughly doubles decode speed on supporting servers. It handles multi-step questions well but occasionally returns an empty final response after reasoning; Agentica retries those automatically. MTP acceleration requires an MTP-capable model download — it is a serving feature, not an accuracy feature.

How to combine them:

- **Run one model per task** and switch under *Settings → LLM* when the current model returns no answer or can't point to its evidence. For a clean second pass, start a new session and give the other model the source paths or extracted evidence explicitly — don't rely on a continued chat's in-flight context.
- **Fast pass, then verify**: run Qwen over a batch of questions, then send only empty, incomplete, or unsourced answers to Gemma. For consequential answers, give the second model the original question and source — not the first model's conclusion — and compare the cited passages.
- **Neither model is an arithmetic authority**: verify important numbers against the original document and use a calculator or spreadsheet for derived figures. If a digit looks wrong in a converted Markdown file, check the source PDF — the transcription, not the reasoning, may be at fault.

On memory-constrained GPUs, load models one at a time rather than keeping both resident. For validated LM Studio load settings (context length, GPU offload, MTP), see [docs/serving_optimization.md](docs/serving_optimization.md).

### Configuration

Most configuration lives in the **Settings** modal (gear/menu icon in the sidebar). Settings are persisted to `settings.json` in the OS app-data directory, next to the SQLite database. Audio transcription setup (local `whisper-cli`, `ffmpeg`, models, and `yt-dlp`) is documented in [docs/audio_transcription.md](docs/audio_transcription.md).

### API keys and the OS keychain

Provider keys (`llm`, `vlm`, `brave`, `tavily`, `you`, `serpapi`, and hosted eval slugs such as `valar`) resolve in this order:

1. environment variable (`LLM_API_KEY`, `VLM_API_KEY`, `BRAVE_API_KEY`, `TAVILY_API_KEY`, `YDC_API_KEY`/`YOU_API_KEY`, `SERPAPI_KEY`/`SERPAPI_API_KEY`, `VALAR_API_KEY`, …)
2. OS credential store (Windows Credential Manager, macOS Keychain, Linux Secret Service/KWallet via `javakeyring`)
3. `settings.json` fallback

Writes go to the OS keychain when available and clear any plaintext settings copy. On platforms where the keychain is unavailable (typically WSL2/headless Linux), Agentica falls back to writing the key to `settings.json` with owner-only permissions and shows the source and a warning in Settings; it does not force re-entry. Existing plaintext keys migrate to the keychain at startup when available.

`settings.json` is restricted to `0600` on POSIX systems. `GET /settings` never returns secret values; it returns `apiKeySet`/`apiKeySource` metadata, and key fields in the UI are write-only with an explicit clear action.

OS keychain storage is **at-rest hygiene**, not a same-user isolation boundary: it protects against accidental file copying, backups, cloud sync, and other local users, but not against malware running as the same user or a compromised process. Stronger isolation requires signed/bundled macOS and MSIX Windows packaging. On Linux, any process of the same user can read Secret Service entries once unlocked. On WSL2, use environment variables or accept the owner-only `settings.json` fallback.

The production launchers clear JVM-control environment variables (`JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, `JDK_JAVA_OPTIONS`, `CLASSPATH`, `LD_PRELOAD`, `LD_LIBRARY_PATH`, `DYLD_*`) and pass `-XX:+DisableAttachMechanism`.

#### Settings Modal Fields

The modal is organized into tabs:

- **General**
  - **Theme**: `light` or `dark`
  - **Show status line**: toggles the status bar at the bottom of the chat pane
  - **Debug mode**: saves VLM input images next to the source document or image for inspection
- **LLM**
  - **Server URL**: OpenAI-compatible LLM server base URL
  - **API Key**: Bearer token for hosted endpoints; leave empty for local LM Studio
  - **Model**: Model identifier sent to the LLM server
  - **API Mode**: `chatcompletions` (default, stateless) or `responses` (stateful)
- **VLM** (optional; when empty the primary LLM is used for vision calls)
  - **Server URL**: Vision LLM server base URL
  - **API Key**: Bearer token for the VLM server
  - **Model**: Vision model identifier
  - **Parallel page transcription**: enable concurrent VLM calls for document pages
  - **Threads**: concurrency limit (1–32) for parallel transcription
- **Web Search**
  - **Provider**: Provider selection (`Auto`, `Brave`, `Tavily`, `You.com`, `SerpApi`, or `Keyless only`)
  - **API Keys**: Individual keys for Brave, Tavily, You.com, and SerpApi (with environment variable fallback support)
  - **PDF text fallback**: Allow PDFBox text extraction when no vision-capable model is configured (default on)
  - **Test Search**: Real-time probe verifying search provider connectivity and authentication

Saved settings take effect immediately for future agent runs without restarting the backend.

#### Environment Variables

Environment variables are read once at startup and used as fallbacks or overrides:

| Variable | Default | Purpose |
|---|---|---|
| `AGENTICA_PORT` | `11211` (backend) / random (desktop launchers) | HTTP port the backend listens on; optional override for debugging |
| `AGENTICA_HOST` | `127.0.0.1` | Address the backend binds to |
| `AGENTICA_TOKEN` | — | Bearer token for the API. When unset, a random per-launch token is generated and printed to stderr (desktop launchers also print the ready URL) |
| `AGENTICA_UI_ROOT` | `../ui` (relative to jar) | Path to the `ui/` folder |
| `LLM_PROVIDER` | `openai` | Primary LLM provider type: `openai` or `ollama` |
| `LLM_BASE_URL` | `http://localhost:1234` | LM Studio / Ollama base URL (launch script / initial default only) |
| `LLM_MODEL` | `google/gemma-4-12b-qat` | Model name (launch script / initial default only) |
| `LLM_API_KEY` | `lm-studio` | Highest-priority override for the primary LLM API key |
| `VLM_API_KEY` | `lm-studio` | Highest-priority override for the VLM API key |
| `BRAVE_API_KEY`, `TAVILY_API_KEY`, `YDC_API_KEY`/`YOU_API_KEY`, `SERPAPI_KEY`/`SERPAPI_API_KEY` | — | Highest-priority overrides for web-search provider keys |
| `VALAR_API_KEY`, `OPENAI_API_KEY`, `ANTHROPIC_API_KEY` | — | Hosted eval-provider key overrides |
| `OLLAMA_BASE_URL` | `http://localhost:11434` | Ollama server URL when `LLM_PROVIDER=ollama` |
| `OLLAMA_MODEL` | `llama3.2` | Default Ollama model |
| `AGENTICA_DESKTOP_URL` / `agentica.desktop.url` | `http://127.0.0.1:<port>/#token=<token>` | Manual override for the URL the JavaFX desktop shell loads |

Environment-supplied `LLM_BASE_URL` / `LLM_MODEL` are only used to seed the initial settings file; once settings have been saved, the persisted values take precedence. Use the Settings modal to change them permanently.

## UI Features

- **Menu dropdown** (top-left): Settings, Debug Log
- **Sidebar**: Session list with create, rename (double-click or title button), delete, and select
- **Chat pane**
  - **Dynamic session titles**: Sessions are automatically titled based on the first agent response
  - **Collapsible agent steps**: Each assistant response shows the plan→act→observe iterations, thinking text, tool calls, and tool results
  - **Live tool progress**: Long-running tools stream progress updates inside the active step
  - **Stop button**: The Send button becomes Stop while the agent is running; clicking it cancels the active run
  - **Token usage**: A chart icon on assistant messages reveals tokens in/out, total latency, and number of LLM turns for that run. When the turn transcribed document pages, the panel breaks the totals down by source — `↳ Text (N calls)` and `↳ Vision (N pages)` — and shows `not reported` for a provider that omits usage rather than a misleading zero
  - **Message actions**:
    - **Copy**: Copy message text to clipboard
    - **Restart**: Restart conversation from any user message (deletes all subsequent messages and data)
- **New session modal**: Name the session and optionally set a working folder. Leaving the folder blank creates a temporary workspace that expires after 7 days; fetched documents persist under its `downloads/` folder across turns.
- **Rename session modal**: Edit the session title inline
- **Permission modal**: Single-target prompts emphasize session approval; multi-target web requests show independent per-target radio choices, a collapsible full URL, and OK/Cancel confirmation
- **Settings modal**: Tabbed UI (General, LLM, VLM, Web) with theme, status line, debug mode, API mode, separate VLM configuration, trusted web domains, and web search engine management
- **Agent Skills**: Bundled spec-compliant `SKILL.md` skills, including `skill-creator`, plus user-installed skills under the app-data `skills/` folder; see `docs/skills.md`
- **Theme**: Light and dark modes, applied immediately and persisted
- **Debug log viewer**: Opens `/log-viewer.html` in a new tab/window with a live WebSocket tail of `agentica.log`
- **Sidebar toggle**: Collapse/expand the session list on narrow screens

---

## Developer Notes

### Recommended dev setup (fast iteration)

#### Terminal 1 — Scala Backend

```bash
cd backend
AGENTICA_PORT=8080 \
LLM_BASE_URL=http://localhost:1234 \
LLM_MODEL=google/gemma-4-12b-qat \
mvn compile exec:java
```

#### Browser

Open `http://localhost:8080/#token=<token>` using the per-launch token the backend prints to stderr (or set `AGENTICA_TOKEN` to pin one).

If the backend runs inside WSL and LM Studio runs on Windows, set `LLM_BASE_URL` to the Windows host IP reachable from WSL, for example `http://172.23.64.1:1234`.

Hot-editing `ui/` JS/CSS files takes effect on the next browser refresh — no rebuild needed.

### Dev-time OTLP Trace Export (Arize Phoenix / Langfuse)

To inspect agent execution spans, token usage, tool calls, and LLM latency in a visual trace waterfall during development:

1. Start Arize Phoenix via Docker Compose:
   ```bash
   docker compose -f docker-compose.dev.yml up -d
   ```
2. Launch Agentica with `AGENTICA_OTLP` set to the OTLP endpoint:
   ```bash
   AGENTICA_OTLP=http://localhost:6006 ./launch.sh   # OTLP HTTP (Phoenix serves it on the UI port)
   # or with gRPC on port 4317:
   AGENTICA_OTLP=http://localhost:4317 ./launch.sh
   ```
3. Open the Phoenix UI at `http://localhost:6006` to inspect live spans (`agent_run` → `agent_iteration` → `chat` / `tool`).

When `AGENTICA_OTLP` is unset (default), trace export is completely disabled with zero overhead. Production stays local-only with no telemetry leaving the machine.

---

### Backend Integration Strategy

The backend serves both the REST/SSE API **and** the static UI files:

- `GET /` → redirects to `/index.html`
- `GET /index.html`, `/css/*`, `/js/*`, `/fonts/*`, `/icons/*` → served from `AGENTICA_UI_ROOT`
- `GET /settings`, `POST /settings` → user-configurable settings; changes trigger provider rebuild in `BackendServer`
- `GET /health` → smoke check returning `{"status":"ok"}`

#### Projects
- `GET /projects` → list project groups
- `POST /projects` → create a project `{name}`
- `PATCH /projects/:id` → rename a project `{name}`
- `DELETE /projects/:id` → delete a project; its sessions move to Ungrouped
- `POST /folders/inspect` → count indexable files and bytes in a candidate working folder for the large-folder hint

#### Sessions
- `GET /sessions` → list all sessions (most-recent first)
- `POST /sessions` → create a new session `{title, model, rootPath?, projectId?}`
- `GET /sessions/:id` → fetch session metadata
- `DELETE /sessions/:id` → delete session and all its messages
- `POST /sessions/:id/title` → rename a session
- `POST /sessions/:id/project` → move a session to a project `{projectId}` or Ungrouped `{projectId: null}`
- `POST /sessions/:id/restart` → restart conversation from a specific user message
- `GET /sessions/:id/messages` → fetch all messages
- `POST /sessions/:id/messages` → append user message and start an agent run (returns 202 with `runId`, `traceId`, `userMessageId`)
- `GET /sessions/:id/stream/:runId` → SSE stream of tokens and lifecycle events
- `GET /sessions/:id/agent-turns` → persisted trajectory steps for each agent run
- `GET /sessions/:id/token-usage` → token usage per LLM call for the session

#### Runs & permissions
- `DELETE /runs/:runId` → request cancellation of an in-progress run
- `POST /permissions/:runId` → resolve a permission grant (denied / once / session / always)

#### Log streaming
- `POST /log/ticket` → issues a short-lived, single-use ticket for the log WebSocket (bearer-authed)
- `GET /log/stream` → WebSocket endpoint; streams `agentica.log` in real time (authenticated via a `?ticket=` one-time ticket)

The bearer token is passed as an `Authorization: Bearer ...` header for most API calls and reaches the UI via a `#token=` URL fragment that is stripped after page load. The log viewer exchanges it for a single-use `?ticket=` since `WebSocket` cannot send headers.

Settings changes via `POST /settings` take effect immediately: `BackendServer` rebuilds the LLM/VLM providers and passes them to `AgentLoop.updateProviders`, so no server restart is required. The endpoint accepts a partial JSON patch; fields omitted from the request retain their persisted values, including advanced settings not shown in the UI.

---

## Data Storage

SQLite database and `settings.json` are stored in the OS-appropriate app data directory (see `AppDirs.scala`).

Existing databases created before `sessions.workspace_kind` need a one-time external migration. New databases get the session columns from `SessionStore.init()` and the `projects` table from `ProjectStore.init()`:

```bash
backend/bin/migrateSessionWorkspaceKind
```

---

## Known Issues

- **Emoji rendering in JavaFX WebView on WSL/Linux** — Some emoji and symbol characters may not render correctly in the JavaFX WebView on WSL or Linux due to limited font support. Local fallback fonts (`NotoEmoji-Regular.ttf`, `Symbola.ttf`) are bundled and served to improve coverage, but full emoji rendering depends on the host OS font stack. Native Windows typically renders better.
- **JavaFX classpath warning** — `Unsupported JavaFX configuration: classes were loaded from 'unnamed module'` appears at startup because JavaFX is on the classpath rather than the module path. This is cosmetic and does not affect functionality.
