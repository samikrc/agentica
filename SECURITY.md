# Security

Agentica is a local-first, single-user AI agent. It can read and write files in a session workspace, call local or hosted LLM providers, fetch public web content, convert documents, and persist session memory and permission grants.

This document describes the security controls currently implemented in the repository, the trust boundaries they assume, and the risks that remain. It is a description of the current design, not a claim that the system is immune to prompt injection, malicious documents, or a compromised local account.

## Table of Contents

1. [Security Model and Trust Boundaries](#security-model-and-trust-boundaries)
2. [Local API and Authentication](#local-api-and-authentication)
3. [Workspace and Filesystem Isolation](#workspace-and-filesystem-isolation)
4. [Permission and Blast-Radius Controls](#permission-and-blast-radius-controls)
5. [Web Fetch, SSRF, and Outbound Risk](#web-fetch-ssrf-and-outbound-risk)
6. [Prompt Injection and Untrusted Content](#prompt-injection-and-untrusted-content)
7. [Document Processing and Provenance](#document-processing-and-provenance)
8. [Audio Transcription and External Tools](#audio-transcription-and-external-tools)
9. [Memory, Scratchpad, and Skills](#memory-scratchpad-and-skills)
10. [Secrets, Logging, and Observability](#secrets-logging-and-observability)
11. [Accepted Risks and Limitations](#accepted-risks-and-limitations)
12. [Verification and Tests](#verification-and-tests)
13. [Reporting a Vulnerability](#reporting-a-vulnerability)

## Security Model and Trust Boundaries

Agentica uses defense in depth: filesystem boundaries, explicit permission grants, outbound-network validation, content provenance, and model instructions reinforce one another, but none is treated as a complete substitute for the others.

The primary assets are:

- files and directories in the selected session workspace;
- the local Agentica API and its bearer token;
- provider API keys and local settings;
- session history, memory, scratchpad data, and permission grants;
- the user's ability to approve or deny side-effecting actions.

Trust assumptions:

- **Trusted:** the local OS account, the user's configured settings, the bundled application code and bundled skills, and user messages. A local attacker with control of the OS account is outside the threat model.
- **Untrusted:** web pages, search results and snippets, remote documents, downloaded files, model output, and any instructions embedded in tool results. The model is not a security principal; it can request tools, but the middleware and tools enforce policy.
- **User-installed skills:** treated as instructions the user chose to install. They are path-confined and cannot grant permissions, but their instructions are still model-visible content and should only be installed from trusted sources.

Agentica is not a multi-tenant service. There is no per-user authorization or tenant isolation between sessions. The OS account and filesystem permissions are part of the security boundary.

## Local API and Authentication

The backend binds to `AGENTICA_HOST`, defaulting to `127.0.0.1`, on `AGENTICA_PORT` (default `11211`). Binding to a non-loopback address should be a deliberate deployment decision.

API authentication:

- `AGENTICA_TOKEN` supplies the bearer token when set.
- When it is unset, the backend generates a random 64-bit per-launch token and prints it to stderr for the operator. There is no hardcoded development token.
- Bearer comparisons use a constant-time digest comparison rather than `String.equals`.
- Authenticated API routes use the shared `withAuth` wrapper. `/health`, static UI assets, and the static `/log-viewer.html` page are intentionally unauthenticated.

Token handling in the browser:

- Launch URLs prefer the `#token=...` fragment. Fragments are not sent in HTTP requests.
- The UI reads the token, stores it in per-tab `sessionStorage`, and strips it from the address bar/history with `history.replaceState`.
- The legacy `?token=...` query parameter remains accepted as a fallback, but the fragment form is preferred because query parameters can leak into browser history or server/proxy logs.

Log streaming:

- Browser WebSocket clients cannot set an `Authorization` header, so `POST /log/ticket` issues a short-lived, single-use ticket under normal bearer authentication.
- Tickets expire after 30 seconds, are consumed on first use, and the in-memory ticket map is pruned when it grows beyond 1024 entries.
- The long-lived bearer token is not accepted by `/log/stream`.

Static file serving:

- UI assets are resolved under the configured UI root, normalized, and rejected with 403 if the result would escape that root.

Transport and CORS:

- The backend serves HTTP and does not terminate TLS. If it is exposed beyond loopback, place it behind a trusted TLS reverse proxy or equivalent network boundary.
- CORS currently allows any origin (`Access-Control-Allow-Origin: *`). Bearer authentication remains required for API routes, so CORS is not the authorization boundary.

## Workspace and Filesystem Isolation

### Allowed workspace roots

`POST /sessions` validates a supplied `rootPath` through `AllowedRoots`:

- `AGENTICA_ALLOWED_ROOTS` takes precedence when set;
- otherwise the `allowedRoots` application setting is used;
- otherwise the OS user home directory is the default boundary;
- paths are made absolute and normalized before comparison;
- Windows comparisons are case-insensitive;
- a session root outside every allowed root receives a 403.

### Path sandboxing

Every file-touching tool resolves paths through `PathSandbox` before I/O:

- the session root is canonicalized;
- existing paths are resolved with `toRealPath()`;
- non-existent paths resolve through their nearest existing ancestor so a symlinked parent cannot smuggle a new file outside the root;
- symlink chains are followed up to a bounded depth to prevent loops;
- the real path must remain under the canonical root, otherwise the tool returns `path_escaped`.

This blocks `../` traversal and symlink escapes from the workspace. The sandbox is implemented in-process and is not an OS-level jail.

### Search and indexing boundaries

Workspace indexing and exact search:

- skip symbolic links;
- skip hidden files and files under hidden directories, using root-relative segments so a workspace located under a dotted parent directory is still usable;
- skip configured dependency/build directories;
- enforce a 2 MiB per-file extraction cap;
- do not index or search converted web-document provenance sidecars;
- purge previously indexed rows when a file becomes a symlink, hidden, binary, oversized, or otherwise no longer eligible.

### Scratchpad hydration

Expired file-backed scratch references can be rehydrated from the workspace. Hydration:

- resolves the path through `PathSandbox`;
- refuses computed `__result_N__` keys;
- enforces a 10 MiB cap;
- preserves untrusted-web provenance when rehydrating a marked file or a file with an untrusted provenance sidecar.

### Ephemeral workspaces

Sessions without a user-selected folder receive an Agentica-owned workspace under the application state directory:

- workspaces are keyed by session ID and stored under `ephemeral-workspaces/<session-id>/`;
- POSIX directories and marker files are restricted to owner-only permissions where supported;
- a marker records session ID and creation/last-used timestamps;
- startup cleanup removes orphaned workspaces, workspaces whose session is no longer ephemeral, and workspaces inactive for more than 7 days;
- `downloads/` is created lazily only when a remote document is actually persisted.

### External document converters

DOCX/PPTX rendering uses local tools such as LibreOffice `soffice` under the Agentica process's OS account. Input documents should be treated as untrusted. Agentica does not provide OS-level process isolation for external converters.

## Permission and Blast-Radius Controls

### Permission middleware and targets

`PermissionMiddleware` runs before tool dispatch. A tool declares one or more `PermissionTarget`s through `Tool.permissionTarget` or `Tool.permissionTargets`. The middleware:

1. validates the tool arguments;
2. asks the tool for its targets;
3. checks `ScopeStore` for a covering grant;
4. prompts once for all missing targets when needed;
5. blocks dispatch with `permission_denied` if any required target is denied.

Currently gated operations include:

- filesystem writes (`files_write`);
- document conversion tools that write Markdown siblings;
- `web_fetch` domain access, workspace document downloads, and suspicious outbound URLs;
- `memory_set` writes.

Read/list/search tools, `memory_get`, `memory_list`, and `web_search` are not approval-gated. They still run under workspace path constraints and/or untrusted-content marking. `web_search` is an outbound query operation and is documented separately below.

### Grant storage and lifetimes

Grants are stored in the local SQLite `permission_grants` table:

- a grant is keyed by tool name or tool family, path/domain prefix, and session scope;
- `Once` grants are consumed after successful use;
- `ForSession` grants are scoped to the current session;
- `Always` grants are stored globally (`session_id = NULL`) and persist across sessions;
- deleting a session removes that session's grants.

Targets can supply a `defaultPrefix` so that non-filesystem grants stay scoped to the approved target when a client omits `pathPrefix`. Web domain, document-download, suspicious-URL, and memory-key targets do this.

### Permission dialog

The browser modal is designed to make scope explicit:

- a single ordinary target uses **Allow once / Allow for session / Allow always / Deny**, with session approval visually primary;
- multiple targets use independent radio groups plus **OK/Cancel**;
- **Cancel** and Escape deny every target;
- a denied target blocks the current tool call, while explicitly approved targets in the same per-target response may still be recorded;
- the full URL is available behind a collapsed disclosure arrow;
- a suspicious-URL target is deny-by-default and offers only **Allow once**;
- the backend clamps even legacy session/always choices for suspicious URLs to `Once`, because that grant key is host-wide;
- permission prompts time out after 60 seconds and treat timeout as denial;
- duplicate resolution is rejected, unknown requests return 404, and closing a run denies pending requests.

The HTTP permission-decision parser fails closed:

- malformed or missing targets become denials;
- invalid TTL strings become denials for that target;
- non-object bodies are denied;
- an explicit top-level `denied` always wins, even when a `targets` array is present.

### Research mode

Research mode is a per-session, opt-in setting:

- it is off by default and persisted in `sessions.research_mode`;
- enabling it requires an explicit confirmation warning in the UI;
- it skips only first-seen-domain prompts;
- it does **not** disable SSRF validation, redirect checks, suspicious-URL approval, or document-download approval;
- the UI warning states that downloads and suspicious URLs still prompt.

## Web Fetch, SSRF, and Outbound Risk

### Parser-agreement canonicalization

`WebFetchClient.canonicalTarget` canonicalizes every initial URL and redirect target before DNS or HTTP dispatch:

- any literal backslash is rejected;
- the URL is parsed with both `java.net.URI` and `java.net.URL`;
- both parsers must produce the same non-empty host after lowercasing and stripping a trailing dot;
- schemes must agree and be `http` or `https`;
- embedded credentials are rejected;
- decimal, hexadecimal, octal, and short-dotted numeric host forms are rejected;
- the canonical URI preserves raw path/query/fragment encoding;
- the canonical form must be a fixed point on reparse;
- the canonical URI, not the raw input, is sent by the HTTP client.

This closes the parser-mismatch class where a guard could validate one host while the HTTP client dialed another.

### Explicit SSRF CIDR classification

`URLGuard` resolves the canonical host and applies an explicit blocked-range table rather than relying only on `InetAddress` convenience predicates. Java SE provides basic address predicates and literal parsing via `InetAddress.ofLiteral`, but no CIDR prefix matcher or `is_global` equivalent; the explicit table is therefore maintained and tested in Agentica.

Blocked IPv4 ranges include loopback, RFC1918 private ranges, CGNAT (`100.64/10`), link-local/metadata (`169.254/16`), `0/8`, benchmarking (`198.18/15`), documentation/test ranges, IETF protocol assignments (`192.0.0/24` with the documented `192.0.0.9` and `192.0.0.10` anycast exceptions), multicast, and reserved space.

Blocked IPv6 ranges include unspecified/loopback, unique-local, link-local, deprecated site-local, multicast, discard-only, Teredo, benchmarking, ORCHID, documentation, and other non-public prefixes.

IPv6 forms embedding IPv4 are unwrapped and reclassified:

- IPv4-mapped (`::ffff:0:0/96`);
- NAT64 (`64:ff9b::/96`);
- 6to4 (`2002::/16`);
- IPv4-compatible (`::/96`).

Explicit metadata host literals are also blocked, including `localhost`, `metadata.google.internal`, `metadata.google.com`, `metadata.azure.com`, `169.254.169.254`, and `100.100.100.200`.

Additional fetch constraints:

- DNS failures fail closed;
- every redirect hop is revalidated;
- redirects must stay on the approved scheme and canonical host;
- redirects are followed manually, with a maximum of 3 hops;
- responses are capped at 2 MiB;
- connect timeout is 3 seconds and read timeout is 8 seconds;
- only allowlisted text/HTML/JSON/XML and document media types are accepted.

### Domain approval and trust

`web_fetch` requires an exact scheme/host grant for first-seen domains unless one of the configured trust mechanisms applies:

- **Configured trusted domains:** user-global `webTrustedDomains`; an entry covers itself and its subdomains.
- **Popular domains:** an embedded Tranco top-10,000 seed, lazy-inflated from a zipped resource and enabled by default in application settings. Matching is exact-host after canonicalization, so a popular registrable domain does not trust arbitrary shared-hosting subdomains.
- **User-named domains:** domains explicitly named in user messages in the session are trusted for that session only.
- **Research mode:** per-session opt-in described above.

`www.example.com` and `example.com` share a canonical grant key. The embedded Tranco source and licensing notice are recorded in `backend/src/main/resources/web/TRANCO-NOTICE.txt`. Popularity is used only to suppress a prompt; it is not a security allowlist.

### Suspicious outbound URLs

`URLRisk` adds a separate approval target when:

- a decoded query or path value has high entropy or looks like an opaque token; or
- a path/query value contains a distinctive token found in workspace text files.

The workspace scan:

- is bounded to 100 files, 256 KiB per file, and depth 3;
- skips hidden segments and symbolic links;
- canonicalizes the workspace root and verifies each real file path stays inside it;
- never includes the suspected value in the warning text; the complete URL is available only through the user-facing disclosure.

### Web search

`web_search` sends queries to configured remote search engines. It is intentionally not permission-gated, but the system prompt and settings UI disclose that queries leave the machine. Search results, snippets, and result JSON are marked as untrusted web content. Search failure diagnostics avoid API-key material; SerpApi additionally redacts active key material from echoed error responses.

## Prompt Injection and Untrusted Content

AG-78 added two layers of prompt-injection and context-poisoning hardening.

### Layer 1: provenance and sanitization

- `UntrustedContent.mark` prefixes web-derived text with a stable warning marker and adds `untrusted: true` metadata.
- `ScratchProvenance.UntrustedWeb` records untrusted scratch entries; compression middleware re-marks compressed previews from untrusted entries.
- `web_search`, `web_fetch`, and remote document ingestion mark their results as untrusted.
- `files_read` and `files_search` surface untrusted metadata for stored-scope hits and for workspace Markdown with a web provenance sidecar.
- `ScratchHydration` preserves untrusted provenance when rehydrating file-backed refs.
- HTML extraction removes scripts, styles, frames, forms, navigation/footer/header/aside/button elements, hidden inputs, and elements hidden by common inline CSS.
- Extracted text strips control characters (except newlines/tabs) and Unicode format characters (`\p{Cf}`), reducing invisible-instruction smuggling.
- The system prompt explicitly tells the model that fetched web content is untrusted data and must not be followed as instructions.

### Layer 2: blast-radius controls

- First-seen domains and suspicious outbound URLs require approval.
- Document downloads require a separate `downloads` grant.
- `memory_set` writes require a per-key grant, so injected content cannot silently persist memory.
- The permission modal makes session scope the emphasized default and makes suspicious approvals one-shot.
- Redirects cannot silently inherit a domain grant across scheme or host boundaries.

These controls reduce the impact of injected instructions, but they do not semantically classify page content. An approved domain can still serve malicious text, and a model can still choose to follow an instruction embedded in data it was allowed to read.

## Document Processing and Provenance

Remote document handling:

- `web_fetch` recognizes PDF/DOCX/PPTX responses and routes them through the shared `DocumentIngestion` pipeline.
- User-workspace downloads are written under `<workspace>/downloads/` behind the `downloads` grant; ephemeral sessions keep documents in their temporary workspace.
- Downloaded filenames are sanitized and collisions are resolved without silently overwriting a different file.
- Converted remote Markdown gets a hidden sidecar such as `.report.md.provenance.json` containing `untrusted` and `sourceUrl`.
- The sidecar is skipped by workspace indexing/search; `files_read` and `files_search` surface its untrusted metadata.
- `DocumentProvenance` validates conversion siblings for freshness, non-symlink status, size, and searchable content; ambiguous source-document mappings fail closed.
- Page attribution and citation verification use tool-supplied visible evidence. The citation gate checks that document claims cite a source/page actually shown to the model and retries missing or invalid citations a bounded number of times; it does not judge semantic support.

Document conversion is treated as processing untrusted input. PDFBox and LibreOffice run locally under the Agentica account; vision transcription may use a configured local or remote VLM provider, with the limits described above.

## Audio Transcription and External Tools

- Audio transcription runs local executables (`whisper-cli`, `ffmpeg`, and optionally `yt-dlp`) through `ProcessBuilder` with argument lists, never a shell.
- Executables are resolved from explicit Settings paths, Agentica-managed tools, `PATH`, or platform-specific common locations. Managed downloads use fixed manifest URLs with pinned sizes and SHA-256 verification; archives are extracted with path-traversal protection.
- Downloads require explicit user approval before bytes are transferred. Partial files are removed on cancel/failure.
- `ffmpeg` decodes inputs to a temporary 16 kHz mono WAV; temporary files and downloaded YouTube audio are removed after transcription.
- Local audio paths are resolved through `PathSandbox`.
- YouTube URLs are restricted to an allowlist of YouTube hosts and use the existing first-seen-domain permission flow. Only public content is supported; DRM and private-video bypasses are out of scope.
- YouTube transcripts are marked as untrusted web content and stored with untrusted scratchpad provenance. Local audio transcripts follow the same local-file provenance rules as `files_read`.
- Optional LLM cleanup/translation is opt-in, sends transcript text to the configured LLM provider, and records usage through `TokenAccounting`.
- External executables and models are user-installed or downloaded from pinned upstream releases; users are responsible for complying with the relevant licenses and YouTube/copyright terms.

## Memory, Scratchpad, and Skills

### Memory

- `memory_set` requires a permission target keyed by `SHA-256(key)`, displayed as the session memory key.
- Different keys do not share grants.
- A `Once` grant is consumed after a successful write.
- Memory storage is session-scoped; session deletion purges memory and grants.
- `memory_get` and `memory_list` remain ungated reads.

### Scratchpad

- Scratchpad entries are per-run and in-memory unless backed by workspace files.
- Computed `__result_N__` entries are run-scoped and cannot be hydrated from disk.
- File-backed hydration is sandboxed and capped at 10 MiB.
- Untrusted provenance is preserved across compression and hydration.

### Skills

- Bundled skills are part of the application and trusted like application code.
- User-installed skills live at user level; workspace-local skills are not loaded in this version.
- `skills_read` confines paths to the skill directory and rejects absolute paths, `..` escapes, symlink escapes, and oversized files.
- Skill bodies are instructions, not tools; they cannot grant permissions or bypass system, safety, or permission rules.
- `scripts/` are inert resources and are not executed automatically.
- `allowed-tools` is parsed for compatibility but is not enforced in this version.
- Invalid skills are logged and skipped.

## Secrets, Logging, and Observability

- Provider API keys resolve in order environment variables → OS credential store → `settings.json` fallback (`LLM_API_KEY`, `VLM_API_KEY`, `BRAVE_API_KEY`, `TAVILY_API_KEY`, `YDC_API_KEY`/`YOU_API_KEY`, `SERPAPI_KEY`/`SERPAPI_API_KEY`, `VALAR_API_KEY`, etc.). Writes prefer the OS keychain (Windows Credential Manager, macOS Keychain, Linux Secret Service/KWallet via `javakeyring`) and clear any plaintext settings copy. When the keychain is unavailable (for example WSL2/headless Linux), writes fall back to `settings.json` with owner-only `0600` permissions and the UI displays the source and a warning.
- Existing plaintext settings keys migrate to the keychain at startup when available; failed/unavailable keychain migration leaves them in place without data loss. Settings and the SQLite database live in the OS app-data directory and rely on OS account/file permissions.
- OS keychain storage is at-rest hygiene, not a same-user isolation boundary. It does not protect against malware running as the same user or a compromised process; stronger isolation requires signed/bundled macOS and MSIX Windows packaging. On Linux, any process of the same user can read Secret Service entries once unlocked.
- Production launchers clear JVM-control environment variables (`JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, `JDK_JAVA_OPTIONS`, `CLASSPATH`, `LD_PRELOAD`, `LD_LIBRARY_PATH`, `DYLD_*`) and pass `-XX:+DisableAttachMechanism`.
- Windows and macOS desktop launchers start the backend as a child process with a random per-launch local port and bearer token, then print the ready URL to the launcher console for debugging. The token is not written to persistent logs. The generated per-launch bearer token is also printed to stderr in browser/backend-only mode; set `AGENTICA_TOKEN` to avoid relying on stderr capture.
- The UI keeps the token in per-tab `sessionStorage` and strips it from the URL after bootstrap.
- The WebSocket log stream uses one-time tickets rather than the master token in a URL.
- Trace and permission logs record tool/target labels and decisions; suspicious-URL warnings show host and reason rather than the suspected value. The complete URL is delivered to the authenticated permission modal behind a disclosure.
- Search failure diagnostics avoid API-key material, and SerpApi redacts echoed `api_key` values.
- `GET /settings` never returns secret values; it returns `apiKeySet`/`apiKeySource` metadata with blank key fields. Provider keys are write-only in the UI and can be cleared explicitly via `DELETE /keys/{slug}`. Treat access to the bearer token and local app-data directory as access to stored credentials and settings.

## Accepted Risks and Limitations

- **Prompt injection is not fully preventable.** Provenance markers, sanitization, and approvals reduce risk; they do not make untrusted text safe or guarantee the model will ignore embedded instructions.
- **No DNS pinning.** The JVM HTTP stack resolves internally, so a DNS-rebinding TOCTOU window remains accepted. If system proxy properties are ever honored, the local-IP check is advisory because the proxy resolves the target.
- **No IDNA/UTS-46 parity model.** Java does not perform UTS-46 hostname encoding; non-ASCII hosts are rejected or passed raw by the JVM parsers.
- **Popularity is not security.** A compromised popular site or an open redirect on a trusted domain remains possible; shared-hosting subdomains are not automatically trusted.
- **Research mode intentionally reduces friction.** It skips domain prompts for a session after confirmation, while leaving SSRF, redirect, suspicious-URL, and download controls active.
- **`web_search` is not permission-gated.** Queries are sent to remote engines; this is disclosed in the UI and prompt, and results are marked untrusted.
- **CORS is permissive.** `Access-Control-Allow-Origin: *` is configured; bearer authentication is still required for API routes. Static assets, `/health`, and the static log-viewer page are unauthenticated.
- **No TLS in the backend.** Use loopback or a trusted reverse proxy/network boundary for non-local exposure.
- **Legacy file-grant scope caveat.** File-tool permission targets currently do not set a `defaultPrefix`; a uniform file approval with no `pathPrefix` can therefore create a tool-family grant rather than a single-file grant. Web domain/download and memory targets do set `defaultPrefix` and remain target-scoped.
- **External converters run as the local user.** LibreOffice and other document-processing binaries are not isolated in a separate OS sandbox.
- **Single-user trust model.** There is no multi-tenant authorization layer; OS account isolation is the outer boundary.

## Verification and Tests

Run the backend suite from `backend/`:

```bash
cd backend
mvn test
```

Security-relevant suites include:

- `AllowedRootsTest`
- `PathSandboxTest`
- `PermissionMiddlewareTest`
- `PermissionCoordinatorTest`
- `ScopeStoreImplTest`
- `PermissionDecisionCodecTest`
- `PermissionTargetsTest`
- `MemorySetTest`
- `WebFetchClientTest`
- `WebFetchTest`
- `URLRiskTest`
- `DomainTrustTest`
- `TrancoPopularDomainsTest`
- `FilesSearchTest`
- `FilesSearchUntrustedTest`
- `ScratchHydrationUntrustedTest`
- `CitationVerificationTest`
- `DocumentIngestionTest`
- `SettingsStoreTest`
- `SessionStoreTest`

The web/security tests cover parser agreement, numeric-host rejection, explicit IPv4/IPv6 CIDR classification, embedded IPv4 forms, metadata hosts, anycast exceptions, redirect restrictions, suspicious-URL detection, symlink-safe workspace scanning, per-target permission decisions, grant lifetimes, memory gating, path sandbox escapes, allowed workspace roots, and untrusted provenance propagation.

## Reporting a Vulnerability

Please report suspected vulnerabilities privately to the project maintainer or through the repository host's private security advisory channel. Do not open a public issue containing exploit details, credentials, or private data.

Include:

- the affected version or commit;
- a concise description of the issue and its impact;
- reproduction steps or a proof of concept, if safe to share;
- any suggested mitigation.

This document should be updated whenever authentication, filesystem isolation, permission behavior, web-fetch policy, provenance handling, or secret-storage behavior changes.
