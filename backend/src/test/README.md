# Backend Tests

This directory contains the backend unit/integration tests and evaluation harnesses.

## Test categories

| Directory | Purpose |
| --- | --- |
| `agentica/agent` | Core agent loop tests — turn scheduling, tool-call parsing, context management, and golden-scenario workflows. |
| `agentica/doc` | Document rendering tests — PDF page rendering and DOCX/PPTX/PDF tool detection. |
| `agentica/llm` | LLM provider tests — OpenAI-compatible request formatting and response streaming. |
| `agentica/session` | Persistence-layer tests — in-memory stores for sessions, messages, runs, and agent turns. |
| `agentica/settings` | Settings store tests — JSON persistence for user-configurable backend settings. |
| `agentica/shell` | Utility tests — tokenization and filesystem path sandboxing. |
| `agentica/tools/files` | File-tool tests — scratchpad handling, sandboxing, and multi-tool chaining. |
| `agentica/testutil` | Shared test utilities — eval harness, eval suite base class, golden-scenario runner, scripted LLM stubs. |
| `agentica/misctests` | Ad-hoc/manual test drivers — not run by `mvn test` (most are standalone `object`s with a `main` method). |
| `agentica/eval` | Evaluation suites — see [Evaluation tests](#evaluation-tests) below. |
| `agentica/decisionModel` | Decision-model runtime tests and benchmark tools — vendor parity, hosted-client contract, bake-off and judge-backtest harnesses. |

## Running tests

```bash
cd backend
mvn test
```

A plain `mvn test` runs the standard unit/integration suite and does **not** execute the evaluation tests. Those are opt-in (see below).

## Evaluation tests

Evaluation suites live under `src/test/scala/agentica/eval` and test the agent against real documents using external LLM/VLM providers. They are intentionally excluded from the default test run.

### Why are they separate?

- They call out to real model endpoints, which may be slow, rate-limited, or unavailable.
- They require a provider configuration file.
- Results are meant for human inspection rather than binary pass/fail assertions.

### Configuration file

Create an active configuration from the example file:

```bash
cp src/test/resources/eval/eval-config.json.example src/test/resources/eval/eval-config.json
```

Edit `src/test/resources/eval/eval-config.json` to select documents and configure your endpoints and models. The file is a run-level object:

```json
{
  "documents": ["ind_nifty50.pdf", "Even OPD Policy Document.pdf"],
  "providers": [
  {
    "label": "local-qwen-vlm",
    "llmBaseURL": "http://localhost:1234",
    "llmModel": "mistralai/ministral-3-14b-reasoning",
    "llmAPIKey": "lm-studio",
    "vlmBaseURL": "http://localhost:1234",
    "vlmModel": "qwen2.5-vl-7b-instruct",
    "vlmAPIKey": "lm-studio",
    "judgeBaseURL": "http://localhost:1234",
    "judgeModel": "claude-3-5-sonnet",
    "judgeAPIKey": "lm-studio",
    "pauseBetweenPhasesMs": 30000,
    "reuseMarkdownCache": true
  }
  ]
}
```

`documents` is a non-empty list of filenames under `src/test/resources/eval` (PDF, DOCX, or PPTX).
Each document requires a matching `<stem>.eval.json` question file. All selected inputs are
validated before any model calls; missing inputs, duplicate documents, empty question sets,
and empty provider lists fail the run instead of silently skipping work. Every document runs
against every provider. Absolute paths and directory traversal are not accepted.

Legacy top-level provider arrays remain readable by provider-only consumers such as
`EvalRescorer`, but `DocEvalTest` requires explicit document selection. To migrate, wrap your
existing array as `{"documents": ["ind_nifty50.pdf"], "providers": <existing array>}`.
The loop script preserves `documents` and uses the first provider as its template, running
one provider from its `MODELS` list per invocation and restoring the original config on exit.
Provider string fields continue to support `${VAR}` environment placeholders.

Provider fields:

- `label` — display name for this provider sweep entry.
- `llmBaseURL`, `llmModel`, `llmAPIKey` — primary LLM (required).
- `vlmBaseURL`, `vlmModel`, `vlmAPIKey` — optional VLM; if omitted the primary LLM is used for vision tasks.
- `judgeBaseURL`, `judgeModel`, `judgeAPIKey` — optional separate judge LLM; if omitted the primary LLM is used as the judge.
- `pauseBetweenPhasesMs` — optional pause (ms) between answer generation and judging so you can unload the answer model and load the judge model on the same server (e.g., LM Studio).
- `reuseMarkdownCache` — optional boolean (default `true`); when `true`, a matching content-addressed Markdown cache entry skips PDF rendering and VLM transcription. Set `false` to force a fresh conversion.
- `temperature` — optional number sent on every eval request (agent, VLM, and judge). Omit to use the server's default; set a low value (e.g. `0.1`) for reproducible results.

You can also point at a config file outside the repo by setting the environment variable or Java system property `DOC_EVAL_CONFIG`.

### Running an evaluation test

All commands below assume you are in the `backend/` directory (where the `pom.xml` lives):

```bash
cd backend
```

The project uses `scalatest-maven-plugin`, so select the suite with `-Dsuites`:

```bash
mvn test -Dsuites=agentica.eval.DocEvalTest
```

If you placed the config at `src/test/resources/eval/eval-config.json`, it will be picked up automatically. Otherwise set the path:

```bash
DOC_EVAL_CONFIG=/path/to/eval-config.json mvn test -Dsuites=agentica.eval.DocEvalTest
```

If you prefer to run from the repository root, add `-pl backend`:

```bash
DOC_EVAL_CONFIG=/path/to/eval-config.json mvn -pl backend test -Dsuites=agentica.eval.DocEvalTest
```

### Session types

Each provider in the config array can include a `"sessionTypes"` array that controls how questions are asked for that provider:

- **`"all-questions-per-session"`** — all questions are asked in one session as follow-up questions, with conversation history accumulating (default if omitted).
- **`"all-questions-per-session-shuffled"`** — the same shared-session strategy, but questions are deterministically reordered (fixed seed `42`) to test robustness to question ordering.
- **`"one-question-per-session"`** — each question is asked in an independent session with no prior conversation history.

You can combine modes per provider, e.g. `"sessionTypes": ["all-questions-per-session", "all-questions-per-session-shuffled", "one-question-per-session"]`. Each gets its own output subfolder.

### Answer → Judge workflow

Pipeline in one JVM for each provider:

1. For each session type: convert PDF → Markdown, score it, and generate all answers.
2. **Once** all session types have their answers, if the judge endpoint is a local LM Studio server, unload every loaded model and pause for `pauseBetweenPhasesMs` ms (defaults to 30 000 ms for local endpoints if not specified).
3. Judge all stored answers across all session types with the configured `judgeProvider`.

This means only **one** model swap per provider, regardless of how many session types are configured. Generated answers and judge results are persisted as JSON in the sweep directory described below.

### Markdown cache

PDF → Markdown conversion is the slowest part of an eval run (page rendering plus one VLM call per page). The harness therefore keeps a persistent, **content-addressed** cache at:

```
~/.local/state/Agentica/evals/.markdown-cache/<key>.md
```

The cache key is a SHA-256 over:

- the SHA-256 of the PDF bytes (filename alone is **not** used),
- the VLM model actually used for conversion,
- the image-enrichment setting, and
- a pipeline version constant (bumped when rendering/prompting changes).

Because the key covers the PDF bytes and the converter model, two files that happen to share a name but differ in content — or the same file converted with a different VLM model — never collide. The VLM endpoint URL is intentionally not part of the key, so switching between equivalent local endpoints (e.g. `localhost` vs an IP address) for the same model does not invalidate the cache.

`reuseMarkdownCache` (per-provider, default `true`) controls reads only:

- `true`, cache hit → the stored Markdown is loaded and the VLM is never called.
- `true`, cache miss → the PDF is converted normally and the resulting Markdown is written to the cache.
- `false` → the PDF is always converted and the cache entry is refreshed, so a forced re-run still updates the cache for subsequent runs.

Cache use does **not** change the workspace layout: whichever Markdown was produced is still copied into every session-type directory, so each session remains an independent sandbox rooted at its own folder.

Whether a run reused or regenerated Markdown is recorded in `manifest.json` under `markdownCache`:

```json
{
  "markdownCache": {
    "enabled": true,
    "hit": false,
    "key": "sha256-of-key-material",
    "pdfSha256": "sha256-of-pdf-bytes",
    "source": "/…/evals/.markdown-cache/<key>.md"
  }
}
```

The cache directory can be relocated with the `AGENTICA_MARKDOWN_CACHE_DIR` system property or environment variable (useful for tests and shared CI caches).

### Output files

For every document run, the harness creates a persistent state workspace under
`~/.local/state/Agentica/evals/doc-eval-YYYYMMDD-HHMMSS` and a parallel measurement-artifact
tree under `~/.local/share/Agentica/logs/doc-eval-YYYYMMDD-HHMMSS` (or the corresponding
`AGENTICA_STATE_DIR`/`AGENTICA_DATA_DIR` locations). The important separation is that the
session workspace contains only searchable document content, while eval records live outside it:

```
~/.local/state/Agentica/evals/doc-eval-20261003-002836/
└── IT Support Analyst - India/
    └── valar-qwen/
        ├── manifest.json
        ├── all-questions-per-session/
        │   ├── IT Support Analyst - India.pdf
        │   └── IT Support Analyst - India.md
        └── one-question-per-session/
            ├── IT Support Analyst - India.pdf
            └── IT Support Analyst - India.md

~/.local/share/Agentica/logs/doc-eval-20261003-002836/
├── result_summary.txt
└── IT Support Analyst - India/
    └── valar-qwen/
        ├── all-questions-per-session/
        │   ├── questions.json
        │   ├── summary.json
        │   └── tool-trace.jsonl
        └── one-question-per-session/
            ├── questions.json
            ├── summary.json
            └── tool-trace.jsonl
```

The source document copy at the document/provider level is used for conversion and scoring;
the copy inside each session-type directory is there so the raw document and its converted
Markdown sibling follow the normal workspace indexing rules. Copying the document first and
then writing Markdown keeps the Markdown fresh enough to supersede the raw document in ranked
search, while searches addressed at the document path redirect to that Markdown evidence.

`manifest.json` remains in the state tree, outside the searchable session workspace. It records
the models, endpoints, and session modes used for that provider sweep (no API keys are written),
plus `evalArtifactsDir`, the provider-level artifact directory in the parallel logs tree. It lets
reporting tools recover which LLM/VLM/judge were used without re-reading the original provider config.

`questions.json` is an array of objects, each containing:

- `id` — stable question identifier from the eval question set (for example `OPD-01` or `NIFTY-04`)
- `question`
- `category` — `"direct"`, `"derived"`, or `"rephrase"`
- `referenceAnswer` — ground-truth answer, including its inline citation when configured
- `referenceCitations` — canonical expected citation strings from the eval question set
- `citedCitations` — canonical citations extracted from the predicted answer
- `actualAnswer` — the agent's final answer (last iteration only)
- `thoughts` — reasoning and intermediate text from earlier iterations
- `toolCalls` — ordered array of raw tool call commands
- `toolCounts` — map of tool name → number of calls
- `status` — `answered`, `timeout`, or `error`
- `attempts` — `1` normally, `2` if a timeout triggered an immediate retry
- `judgeStatus` — `judged`, `judge-timeout`, `judge-error`, or `skipped`
- `verdict` — `correct`, `partial`, or `wrong` (when judged)
- `judgeScore` — numeric score derived from `verdict` for averaging
- `judgeRationale`
- `citationVerdict` — `correct`, `partial`, or `wrong` when citation judging ran
- `citationScore` — numeric citation score derived from `citationVerdict`
- `citationRationale`

`summary.json` contains the Markdown score breakdown, the average factual judge score (over judged answers only), factual verdict counts, the separate `averageCitationScore`, `citationVerdicts` counts, citation coverage counts, status counts, retry counts, final-attempt and all-attempt tool counts, LLM usage, index warm-up state, and a reference to `questions.json`.

`tool-trace.jsonl` is appended as questions complete. It records one bounded JSON-lines record per tool call, including the rendered-output hash and preview, inline-vs-scratch-reference disposition, displayed search-hit metadata, and execution-level search pass counts. Full raw outputs are opt-in for local diagnosis with `AGENTICA_EVAL_TRACE_FULL=1`.

`result_summary.txt` is the human-readable cross-sweep report for the run. The Maven/Test runner may additionally capture console output in `backend/logs/eval-<provider>.log`; that file is runner diagnostics, not an eval result artifact.

### Aggregating results across runs

`backend/src/test/scala/agentica/eval/eval-report.sc` is a standalone Scala-CLI script that scans persisted eval run folders and their parallel per-run logs artifact trees, supporting both the current layout and legacy state-tree-only runs. It prints a summary for each sweep, including the models used and the same statistics shown in `summary.json`:

```bash
scala run backend/src/test/scala/agentica/eval/eval-report.sc --

# or point it at a custom evals root:
scala run backend/src/test/scala/agentica/eval/eval-report.sc -- /path/to/evals
```

### Re-scoring persisted answers (`EvalRescorer`)

`agentica.eval.EvalRescorer` re-judges the answers saved in a run's `questions.json`
files **without re-running answer generation**. Use it to recover runs whose judge
calls failed (endpoint down, model not loaded) or to compare judge variants
(prompt, rubric, model) against an existing baseline.

It is driven by the `RESCORE_ARGS` environment variable through a gated suite:

```bash
# Repair mode (default): re-judge answers whose judge call failed or was disabled
# (judgeStatus = judge-timeout / judge-error / disabled), update files in place.
RESCORE_ARGS="latest" mvn test -Dsuites=agentica.eval.EvalRescorerSuite

# Target an explicit run directory instead of the most recent doc-eval-*:
RESCORE_ARGS="/abs/path/doc-eval-20261011-053012" mvn test -Dsuites=agentica.eval.EvalRescorerSuite

# Dry run — list how many answers per sweep would be re-judged; no judge calls.
RESCORE_ARGS="latest --dry-run" mvn test -Dsuites=agentica.eval.EvalRescorerSuite

# Compare mode — re-score EVERY answered question into side-by-side files
# questions.<label>.json / summary.<label>.json; canonical files untouched.
RESCORE_ARGS="latest --label=gptoss-v2 --judge-model=google/gemma-4-12b" \
    mvn test -Dsuites=agentica.eval.EvalRescorerSuite

# Rejudge every answered question in place and refresh reference answers/citations
# from the matching .eval.json before judging (no answer regeneration).
RESCORE_ARGS="/abs/path/doc-eval-20261226-115153 --rejudge-answered --refresh-references" \
    mvn test -Dsuites=agentica.eval.EvalRescorerSuite

# Rejudge only citation fields for answers whose citation verdict is not "correct";
# factual verdicts are preserved.
RESCORE_ARGS="/abs/path/doc-eval-20261226-115153 --rejudge-citation-noncorrect" \
    mvn test -Dsuites=agentica.eval.EvalRescorerSuite

# Judge endpoint overrides (defaults come from eval-config.json judge fields,
# falling back to the primary LLM fields):
RESCORE_ARGS="latest --judge-url=http://localhost:1234 --judge-model=openai/gpt-oss-20b" \
    mvn test -Dsuites=agentica.eval.EvalRescorerSuite
```

Behaviour notes:

- `latest` resolves to the most recently modified `doc-eval-*` directory under
  `~/.local/state/Agentica/evals/` — smoke-test runs also create such directories,
  so prefer an explicit path for real runs.
- Before judging, the tool pre-flights `GET <judge-url>/v1/models` and aborts if the
  endpoint is unreachable or does not serve the configured model id.
- Repair mode backs up `questions.json`/`summary.json` to `.bak` on the first run
  only (subsequent repairs keep the true original).
- Every re-scored entry is stamped `"rejudged": true`, `"rejudgeModel"`, and
  `"rejudgedAt"`; the previous verdict is appended to a per-question
  `judgeHistory` array so original scores are never lost.
- Compare mode re-scores all `status=answered` questions; repair mode only touches
  answered questions whose `judgeStatus` is `judge-timeout`, `judge-error`, or `disabled`.
- `--rejudge-answered` extends repair mode to every answered entry in place;
  `--refresh-references` reloads `referenceAnswer` and `referenceCitations` from the
  matching `.eval.json` question set before judging.
- `--rejudge-citation-noncorrect` rejudges only citation fields for entries whose
  citation verdict is not `correct`, preserving factual verdicts.
- When reference citations are present, the judge returns a separate factual verdict
  and citation verdict; citation scores are reported separately and do not alter the
  factual `averageJudgeScore`. Citation judging is lenient about extra pages: every
  reference citation must be covered, but additional citations to other pages or
  documents do not lower the verdict.
- The run argument may be either the state run directory or its parallel
  `~/.local/share/Agentica/logs/<run-id>` artifact directory. Repair backups and
  compare-mode files are written beside whichever canonical `questions.json` was found.

### Adding a new evaluation suite

1. Extend `agentica.eval.EvalSuite`.
2. Add the `@DoNotDiscover` annotation to the concrete class so it is not auto-run.
3. Call `loadProviderConfigs()` to read the active provider sweep.
4. Add any required question/resource JSON files under `src/test/resources/eval`.

### Decision-model benchmarks

Two standalone tools and a parity suite cover the decision models: the embedded ONNX
runtime (`InternalDecisionModel`) and hosted Valar decision models
(`HostedDecisionModel`), both behind the shared `Decider` contract. Everything is
driven by one configuration file, in the same spirit as the eval config.

#### Configuration

```bash
cp src/test/resources/decisionModel/decision-config.json.example \
   src/test/resources/decisionModel/decision-config.json
```

The file is gitignored and read fresh from disk on every run. A missing file fails with
a clear message — there is deliberately no example or classpath fallback, because sample
settings would make a run look configured when it is not.

```json
{
  "providers": [
    { "label": "decima-base-clean", "engine": "local", "model": "decima-base-clean-int8", "skip": false },
    { "label": "elephant-1", "engine": "hosted", "baseURL": "https://api.valarhq.ai",
      "model": "elephant-1", "apiKey": "${VALAR_API_KEY}", "completionWindow": "standard",
      "requestTimeoutSeconds": 60, "skip": true, "limit": 5 }
  ],
  "corpora": ["decisionModel/corpus.json", "decisionModel/vendor-decima-bench.json", "decisionModel/parity-decima.json"],
  "variants": ["baseline", "rubricInState", "bareOptions", "answerFirst", "binaryStrict", "binaryLenient"],
  "sample": { "rebuild": false, "runs": 25, "target": 100, "judgeModelPrefix": "qwen" }
}
```

Provider fields:

- `label` — unique output name; also the report title.
- `engine` — `local` (ONNX folder under `AppDirs.modelsDir`, i.e.
  `~/.local/share/Agentica/models/`) or `hosted` (Valar Decisions API).
- `model` — local folder name, or hosted model id (`elephant-1`).
- `baseURL`, `apiKey`, `completionWindow`, `requestTimeoutSeconds` — hosted only.
  `apiKey` is normally `"${VALAR_API_KEY}"`; `${VAR}` placeholders resolve from the
  environment or `local.conf`, same as the eval config.
- `skip` — keep the entry configured without running it. Applies to both engines; the
  example keeps the hosted provider skipped so an accidental run cannot spend money.
- `limit` — optional cap on cases per corpus (bake-off) or per variant (judge backtest).
  Cost control for hosted runs; **a limited run is a smoke test, not a comparison** —
  a handful of cases makes per-class metrics meaningless.

`corpora` applies to the bake-off, `variants` and `sample` to the judge backtest; keys a
tool does not need are ignored.

#### `DecisionBakeoffMain` — provider × corpus benchmark

```bash
mvn test-compile exec:exec -Dexec.classpathScope=test \
  -Dexec.args="--enable-native-access=ALL-UNNAMED -classpath %classpath agentica.decisionModel.DecisionBakeoffMain"
```

`--enable-native-access=ALL-UNNAMED` suppresses the JDK 24+ restricted-native-access
warning emitted when ONNX Runtime loads its native library. It must be passed inside
`exec.args`: setting that property replaces the plugin's `<arguments>` block entirely, so
flags declared in the pom are not applied.

Corpora support two shapes:

- `{"cases": [...]}` — gold-labelled items (`name`, `family`, `kind`, `state`,
  `question`, `options`, `expected`). Used by `corpus.json` and
  `vendor-decima-bench.json`.
- `{"fixtures": [...]}` — parity fixtures (`state`, `question`, `kind`, `choices`,
  `probabilities`). The expected label is the argmax of the reference distribution and
  the full distribution is retained, so the run reports mean absolute probability
  difference and KL divergence against the reference. Parity fixtures are decima's own
  outputs, so decima-family models look closest by construction — read the divergence as
  *relative* model distance, not accuracy.

Reports per provider/corpus cover accuracy, mean p(gold), per-family accuracy, order-flip
stability (local engines only, to avoid doubling hosted spend), truncations, p50/p95
latency and a failure listing.

#### `DecisionJudgeBacktest` — rendering variants over real eval judgments

```bash
mvn test-compile exec:exec -Dexec.classpathScope=test \
  -Dexec.args="--enable-native-access=ALL-UNNAMED -classpath %classpath agentica.decisionModel.DecisionJudgeBacktest"
```

Phase A builds or reuses a frozen sample of real qwen-judged eval answers:

1. scan the eval state tree (`~/.local/state/Agentica/evals`) and the parallel logs tree;
2. keep sweeps whose `manifest.json` `judgeModel` starts with `sample.judgeModelPrefix`;
3. keep the last `sample.runs` runs, harvest judged answers, and deduplicate identical
   (document, question, answer) triples;
4. sample `sample.target` cases, minority-verdict-first (wrong → partial → correct) and
   round-robin across questions, so scarce wrong/partial answers are included and every
   question contributes equally.

The sample is written to `~/.local/share/Agentica/decision-judge/sample.json` and reused
on later runs; set `sample.rebuild: true` to regenerate it after new eval runs land. Reuse
is what makes runs comparable — every provider and every variant sees identical cases.

Phase B runs the configured variants per provider:

| variant | framing | isolates |
| --- | --- | --- |
| `baseline` | score-3 | judge-order triple with rubric-compressed option descriptions |
| `rubricInState` | score-3 | whether making the judge's rules visible changes behaviour |
| `bareOptions` | score-3 | how much the option descriptions contribute |
| `answerFirst` | score-3 | truncation position (candidate answer protected from the tail cut) |
| `binaryStrict` | noul | fully correct vs partial-or-wrong (acceptability gate) |
| `binaryLenient` | noul | fundamentally wrong vs not (pre-filter) |

Phase C writes per-provider `-results.json` (aggregate metrics plus per-case verdicts and
probabilities, joinable across runs by case id), `-report.md` (tables, confusion matrices,
calibration sketch, concordance, per-case section) and a run-level `verify.html` — a blind-first
manual-verification UI: cases shuffled with a fixed seed, qwen verdicts and model
probabilities hidden until the reviewer commits their own verdict, labels exportable as
JSON. `sample.json` and `config.json` snapshots are copied into the run directory.

Reading the metrics: raw agreement is misleading because the eval corpus is dominated by
correct answers. **Partial recall** (of qwen-partial cases, how many the model also calls
partial) is the decisive number, with leniency (partial→correct) as its complement; also
watch the monotonicity of mean expected level across qwen classes and, for binary variants,
target recall against false alarms.

#### Running, cost and outputs

Add `--dry-run` to either tool to print the rendered request payloads without sending
anything — the safe way to verify hosted request shapes before spending calls.

Cost scales as providers × variants × cases for the backtest and providers × corpora ×
cases for the bake-off; hosted providers bill per decision. A full three-model backtest is
600 hosted decisions for the hosted provider alone. To trim spend, reduce `variants` (which
applies to every provider, keeping the comparison like-for-like) before reducing cases.

Both tools write timestamped directories under `~/.local/share/Agentica`:
`decision-judge/<run-ts>/` and `decision-bakeoff/<run-ts>/`. Generated reports and results
are never committed; only inputs (corpora, parity fixtures, the example config and the
verify template) live under `src/test/resources/decisionModel/`.

#### Tests

- `LocalDecisionModelParityTest` — local ONNX parity against committed vendor reference
  fixtures: decima distribution fixtures asserted within 0.02 through `decide`, and Julia
  internals (token ids, markers, qtype, truncation, logits) asserted layer by layer. Parity
  is local-only by design: a hosted model *is* the vendor runtime, so there is no
  independent reference to compare it against.
- `DecimaBenchParityTest` — accuracy floors on gold-labelled vendor bench items
  (agnews/xnli/sst5); a CI guard that tokenization/rendering/scoring collapse toward chance.
- `JuliaVendorReferenceTest` — vendor reference rows for the Julia serialization contract.
- `HostedDecisionModelTest` — HTTP contract tests against a local stub server: per-kind
  payload shapes, auth header, response mapping and error surfacing. No network access.

All parity and bench tests cancel cleanly when model artifacts are absent, so the suite
stays green on machines without the models.

### How the default skip works

`EvalSuite` subclasses annotated with `@DoNotDiscover` are not discovered during a plain `mvn test` run. When selected explicitly, the suite loads the provider config; if none is found, the tests are canceled with a clear message rather than failing.
