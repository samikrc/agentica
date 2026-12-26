# Serving & Evaluation Optimization Notes

Consolidated tuning decisions for running Agentica against a local LM Studio
server — both the LMS-side model settings and the Agentica-side knobs that
affect accuracy, latency, and eval reproducibility.

---

## LM Studio server settings

### Context length

| Role | Recommended | Rationale |
|---|---|---|
| Agent LLMs | **40960** | History is capped at 8K tokens, but **tool-result turns are not budgeted and accumulate for the whole run**: with `BODY_BUDGET_CHARS = 15000` (~3.75K tokens each), 10 iterations of full-budget results exceed 32K before history is added. 40K covers the realistic worst case; the durable fix is budgeting tool-result turns (see note below). |
| Judge LLM | **40960** | Same provider path |
| VLM (`lfm3-vl-2b`) | **16384** | Peak request ≈ 8–10K (prompt + page image tokens + Markdown output) |

**Why tool results dominate.** `AgentLoop` appends every tool result of the run to
`toolResultTurns` and sends the whole list on each iteration; only *history* is capped by
`contextBudgetTokens`. Before Oct 2026 each large result was ~2K tokens, so the old "~8K
tool results" assumption held. `BODY_BUDGET_CHARS` was then raised to 15,000 for eval
quality (see `agent_loop_runtime.md` §4.5), roughly doubling the per-result cost. Two
options: raise context (done above, cheap at these model sizes) or budget tool-result
turns — keep the newest N results and replace older ones with a one-line marker so the
model knows something was elided.

Do **not** set context to the model maximum (e.g. Qwen's 262144): the KV cache
won't fit on a 12 GB card, and attention cost grows with window size. Verified
empirically — `qwen3.5-9b-mtp` at 262144 context averaged 25.2 s/question; at
32768 (with max draft tokens 6) the same eval averaged 5.4 s/question, a 4.7×
speedup with no quality loss (1.00 → 0.98 avg judge score, within noise).

### Sampling

- **Eval runs: temperature 0.1**, sent explicitly by the harness
  (`eval-config.json → "temperature"`). Applied to agent, VLM, and judge calls.
  LMS server default of 1.0 produced large run-to-run score swings
  (Ministral: 0.20–0.95 on identical setups).
- Interactive app sends no temperature → uses server default.

### GPU offload

Start from **all layers on GPU** and reduce only if the model does not fit —
any layer on CPU costs several × decode speed. But "fits" means fits *well*,
not loads-without-error: near the VRAM ceiling llama.cpp spills dense tensors
silently and decode collapses (gpt-oss-20b measured 17.9 tok/s at 21 of 24
layers vs 5.7 tok/s at 22 — a 3× cliff one layer apart). There is no warning;
the only reliable test is a throwaway streamed generation after every load.

Approximate Q4/Q6 weights: 9B ≈ 5–6 GB, 12–14B ≈ 7–9 GB, e4b ≈ 3–4 GB,
gpt-oss-20b ≈ 12 GB. For models at or over the card's capacity, sweep the
offload layer count one at a time and keep the fastest setting that stays
clear of the cliff — the optimum is often 1–3 layers below maximum, leaving
those layers *entirely* on CPU (dense and experts together). For large MoE
models that cannot fit even majority-offloaded, see the cpu-moe section below —
but note its mixed record per model.

### Oversized MoE models: cpu-moe offload + expert cache

The all-layers rule breaks when the model physically cannot fit — e.g.
`gemma-4-26b-a4b-qat` (~14–15 GB at Q4_0) on a 12 GB card. For **MoE** models
the better split is: dense tensors (attention, embeddings, shared experts)
fully on GPU, expert weights streamed from system RAM, hot experts cached in
VRAM. Expert weights dominate MoE size but only the active ones (~4B of 26B
here) are read per token, so CPU residency costs far less than for dense
layers.

Configuration (validated 2026-11-26 on RTX 4080 12 GB):

- **GPU offload: max/all** — after experts are forced out, the dense remainder
  (~5 GB incl. KV at 40960 context, 1 slot) fits easily.
- **cpu-moe layers: slider maximum** — forces all expert tensors to system RAM;
  overshooting the true layer count clamps harmlessly.
- **MoE expert cache: 4096–5120 MiB** — the critical knob. Measured decode:
  7.1 tok/s dense partial offload → 6.7 cpu-moe with no cache → **15.6 tok/s
  with 5120 MiB cache**; 13.3 tok/s sustained over 3.3K-token generations;
  ~400 tok/s prompt ingestion. Leave ≥1–1.5 GB VRAM headroom for activations
  on long prompts.
- **q8_0 K/V cache quantization** frees VRAM for the cache — but note it only
  *frees* memory: with a manually pinned layer count nothing automatically
  spends it, and quantization alone slightly *costs* speed. Slot count is **not**
  a memory knob: with LM Studio's unified KV cache, measured VRAM at 1 vs 4
  max-concurrent-predictions was byte-identical (11,253 MiB, gpt-oss-20b,
  2026-12-09), so don't lower slots expecting headroom.
- CPU thread pool matters: experts are computed CPU-side; 7 threads
  bottlenecked, 15 performed better.
- Watch for the load-log warning about mmap with CPU tensor overrides; the
  first generation after load is cold (pages experts from disk, ~2× slower) —
  warm the model with one throwaway generation before measuring or running
  evals.

**This recipe does not transfer across MoE models.** It was validated on Gemma
26B-A4B and failed badly on `gpt-oss-20b` on the same card (measured 2026-12-08):
cpu-moe 24 layers + 5120 MiB cache decoded at ~2.5 tok/s, and even a minimal
cpu-moe 3 + 1024 MiB cache split managed only 3.5 tok/s — versus 17.9–18.8 tok/s
for ordinary partial layer offload (see the gpt-oss-20b note below). The cache
helps *small-batch decode* only; llama.cpp's own docs state that large prompt
batches upload the experts they use regardless, and every host-to-device expert
transfer costs far more than computing the layer fully on CPU. Treat cpu-moe as
a per-model experiment, never a default.

### Validated per-model notes

- **`openai/gpt-oss-20b`** (arch `gpt-oss`, MoE 20.9B total / 3.6B active,
  MXFP4 ≈ 12 GB, 24 layers, 4 active experts of 32): does **not** fit a 12 GB
  card whole, and the winning split is plain partial layer offload, measured
  2026-12-08 on RTX 4080 12 GB by sweeping one knob at a time with a streamed
  short prompt (72–102 completion tokens, reasoning effort medium):

  | GPU layers (of 24) | Decode | Notes |
  |---|---|---|
  | 20 | 12.4 tok/s | leaves GPU capacity unused |
  | **21** | **17.9–18.8 tok/s** | **baseline — use this** |
  | 22 | 5.7–6.0 tok/s | VRAM overcommit cliff: loads fine, runs slow |

  Full configuration: context **24576**, GPU offload **21**, cpu-moe **0**,
  expert cache **0**, CPU threads 7, Flash Attention on, K/V q8_0, 4 concurrent
  slots (irrelevant for sequential judging). Keep **Number of Experts at 4** —
  that is the trained routing width, not a performance knob. Two failure modes
  measured: (a) 22+ layers overcommits VRAM and llama.cpp spills dense tensors
  with no warning beyond slowness; (b) any cpu-moe split forces per-token
  host-to-device expert transfers that dominate everything — a layer fully on
  CPU (dense *and* experts, no copying) is far cheaper than a layer whose
  experts shuttle across PCIe. Wall-clock per judge call is dominated by prompt
  ingestion, not decode: a ~9k-token document prompt costs ~53 s cold, ~30 s
  when the previous call shared the document prefix. KV prefix reuse across
  requests is real but partial, so batch same-document cases adjacently and put
  the document text *first* in the prompt, before the case-specific part.
  Budget ~30–60 s per grounded judge call at these settings.
- **`ornith-1.5-9b-uncensored`** (arch `qwen35`, dense 9B, Q4_K_S ≈ 5 GB): full GPU
  offload + 40960 context validated 2026-11-29 — 17.6 tok/s decode on the eval
  workload. No MTP support (MTP heads do not survive fine-tune merging), so treat
  ~15–20 tok/s as the non-MTP baseline for dense 9B models rather than qwen's
  MTP-accelerated ~31 tok/s. An unconfigured load ran at 2.5 tok/s (CPU-speed —
  either default-context KV pressure or load-time offload while another process
  held VRAM); offload decisions are made once at load and never revisited, so a
  model that loads while the card is busy stays slow even after the card frees.
  Always verify decode speed with one throwaway generation after loading.
- **Behavioral note**: uncensored fine-tunes may ignore "answer only what is
  asked" — ornith's eval answers were correct on facts but padded with unsupported
  elaborations (3 partial verdicts, all over-generation, none retrieval).

### Speculative decoding (Qwen MTP)

- `Speculative Decoding: MTP` — enabled.
- `Max draft tokens: 6` (default 3 is conservative; draft tokens are verified
  against the target model so more drafts never hurt correctness — only wasted
  compute if rejected).
- `Draft probability: 0` = draft unconditionally (correct for MTP).

### Other

- **Flash Attention: on** — free speed/VRAM win.
- **Keep Model in Memory / Try mmap(): on.**
- **K/V cache quantization:** optional `q8_0` if VRAM-constrained at larger
  contexts; skip at 16–32K.
- **Max concurrent predictions:** irrelevant for memory (see above) and for sequential workloads; leave the default. Parallel request streams share the GPU and halve-ish per-stream decode — measured on gpt-oss-20b, and they interleave documents in the KV cache, hurting prefix reuse.

---

## Agentica-side knobs

| Knob | Value | Where |
|---|---|---|
| `contextBudgetTokens` | `8000` | `AppSettings` — cap on *history* messages only (newest-first); tool results are outside the budget |
| `BODY_BUDGET_CHARS` | `15000` | `Presentation` — max chars per tool result body (~3.75K tokens); raised from 8000 for eval quality, see `agent_loop_runtime.md` §4.5 |
| `WorkspaceIndexer.DefaultBudgetMs` | `2500` | `WorkspaceIndexer` — per-search refresh budget; the first search in a fresh workspace is slower and may report `index: partial` |
| `MaxFusedHits` | `200` | `FilesSearch` — ceiling on the fused result list (rendered as `200+`) |
| `MaxScanFiles` / `MaxScanBytes` | `2000` / `50 MB` | `FilesSearch` — exact-arm scan budget per call |
| `ChunkLines` / `OverlapLines` | `60` / `10` | `Chunker` — chunk size and overlap for the FTS5 index |
| `TextExtractor.MaxFileBytes` | `2 MB` | `TextExtractor` — largest file considered for indexing |
| `RenderDPI` | `150` | `PDFPageRenderer` — page rasterization DPI for VLM input |
| `MaxImageDimension` | `1200` | `PDFPageRenderer` — longest-side cap before VLM call; tuned via the `VLMCompareTest` sweep (see `VLM-Experiment-Summary.md`) |
| `DefaultImageDimension` / `DenseImageDimension` | `1200` / `1600` | `ImageTranscription` — longest-side caps for source images; dense newspaper/mixed images use 1600 pending real-sample tuning |
| `ImageNormalizer.MaxImageBytes` / `MaxDecodedPixels` | `10 MB` / `50 MP` | source-image safety caps checked before full decode |
| `vlmParallelism` | `4` | `AppSettings` / VLM settings tab — concurrent page transcriptions |
| `temperature` | `0.1` | `eval-config.json` — sent on every eval request |
| `questionTimeoutMs` | `150000` | `DocEvalTest` |

### Retrieval indexing and eval reproducibility

Refresh-on-search makes the *first* search in a workspace different from later ones: it
pays the indexing cost and can return `index: partial`. Doc-eval creates a fresh workspace
per sweep, so question 1 runs against a colder index than question 8 — a source of
run-to-run and ordering variance on top of the temperature-0.1 work above.

- **Warm the index before generating answers**: an explicit indexer call in the harness
  (`WorkspaceIndexer.refresh` over the sweep workspace, outside any agent run) so every
  question sees a complete index. A throwaway `files_search` also leaves workspace rows
  behind — they are keyed by workspace root, not run — but it indexes only within the
  search-time budget and so can stop short of convergence; the direct call is the
  budget-controlled form. Note the harness must wire a real `SearchIndex` into the agent
  loop first — without one the ranked arm is inert and there is nothing to warm.
- **Record index state** (`complete` vs `partial`, pending count) in `summary.json`
  alongside `llmUsage`.
- **PDF-heavy workspaces need several searches to converge**: PDFBox text extraction
  measures ~150–200 ms/page (`agent_loop_runtime.md` §7.5.12), so a 50-page document costs
  8–10 s of indexing. Text files are indexed first; raw documents follow.
- **Pre-AG-31 baselines are not directly comparable**: `files_search` now returns ranked,
  paged pages, so tool-call and iteration counts shift by design. Re-baseline before
  comparing runs across the change.

### Document conversion caveat

150 DPI → ~1275×1650 px per page, then downscaled to 1200 px longest side.
Dense financial tables at 6–7 pt fonts land at ~5 px effective height — the
known fragile zone for digit fidelity. If nifty50-style tables show digit
errors, sweep `maxImageDimension` 1600–2000 via `VLMCompareTest` before
changing the global default. Source-image transcription currently uses 1200 px
by default and 1600 px for newspaper/mixed images; tune those constants on real
handwriting/newsprint samples before changing them.

---

