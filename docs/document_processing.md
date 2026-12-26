# Document Processing Architecture

## 1. Overview

Agentica's document intelligence subsystem provides a unified pipeline for reading, understanding, and generating DOCX, PPTX, PDF, and image-based documents. It targets both structured enterprise workflows (branded templates, job descriptions, reports) and fully free-form AI-generated documents from web content, uploaded files, or user prompts.

**Design principle:** Keep semantic content generation (AI) strictly separate from layout/format rendering (templates and renderers). The canonical interchange format between these two layers is Markdown.

**Ingestion approach:** Vision-First — each document format is rendered to per-page or per-slide images by a format-specific JVM renderer, then a Vision LLM converts each image to Markdown. Source images (handwritten notes, printed-page photos, and newspaper clippings) enter the same vision pipeline directly after EXIF orientation, safety caps, and type-aware resizing. The resulting Markdown is persisted as `<document>.md` alongside the source file (e.g., `report.pdf` → `report.md`) so that subsequent sessions can reuse it without re-running the Vision LLM. This eliminates the Python/Docling subprocess dependency and leverages a separately configurable Vision LLM (VLM) for fast, cost-effective page transcription.

**Output approach:** All Markdown → DOCX and Markdown → PDF conversions use LibreOffice headless, which is already required for DOCX rendering. No additional system tools are needed for output generation.

---

## 2. Architecture

```text
┌──────────────────────────────────────────────────────────────────┐
│                      INGESTION PIPELINE                          │
│                                                                  │
│      PDF               PPTX                  DOCX                │
│       │                 │                     │                  │
│       ▼                 ▼                     ▼                  │
│   PDFBox            POI XSLF           LibreOffice               │
│  (JVM, page        (JVM, slide         headless                  │
│   render)           render)            (page render)             │
│       │                 │                     │                  │
│       └─────────────────┴─────────────────────┘                  │
│                         │                                        │
│                Page / Slide Images (PNG)                         │
│                         │                                        │
│                         ▼                                        │
│               [ Vision LLM (multimodal) ]                        │
│                         │                                        │
│                         ▼                                        │
│           Markdown per page / slide, assembled                   │
└──────────────────────────────────────────────────────────────────┘

Source images skip the format-specific renderer row and enter the same VLM stage after `ImageNormalizer` orientation, safety validation, and type-aware resizing.
                          │
                          │  (canonical format — READ ONLY)
                          ▼
┌──────────────────────────────────────────────────────────────────┐
│                   MARKDOWN LAYER (AI ZONE)                       │
│                                                                  │
│   • AI prompting / reasoning                                     │
│   • Semantic editing and enrichment                              │
│   • RAG / vector search source                                   │
│   • Free-form document generation target                         │
└──────────────────────────────────────────────────────────────────┘
                          │
          ┌───────────────┼────────────────────┐
          │               │                    │
          ▼               ▼                    ▼
┌──────────────┐ ┌────────────────┐ ┌──────────────────────────────┐
│ FREE-FORM    │ │ TEMPLATE-BASED │ │ IN-PLACE EDITING             │
│ OUTPUT       │ │ OUTPUT         │ │                              │
│              │ │                │ │ docx4j (DOCX)                │
│ LibreOffice  │ │ docx4j         │ │ Open existing .docx,         │
│ Markdown →   │ │ Fill           │ │ locate section by anchor     │
│   DOCX       │ │ placeholders   │ │ (SDT, heading, proximity),   │
│   PDF        │ │ in branded     │ │ replace text runs preserving │
│              │ │ .docx          │ │ <w:rPr> styles, save back.   │
│              │ │ templates      │ │                              │
│              │ │                │ │ POI XSLF (PPTX)              │
│              │ │ LibreOffice    │ │ Find shape by slide + name,  │
│              │ │ → PDF opt.     │ │ replace XSLFTextRun,         │
│              │ │                │ │ save back.                   │
└──────────────┘ └────────────────┘ └──────────────────────────────┘

ROUND-TRIP EDITING PATTERN
───────────────────────────
  Existing DOCX
       │
       ├──► LibreOffice (render) ──► Vision LLM ──► Markdown   (AI reads — never written back)
       │                                                │
       │                               AI identifies section + produces new content
       │                                                │
       └──► docx4j ──────────────────────────────────────────► Modified DOCX  (OOXML only)
```

---

## 3. Ingestion Pipeline (Vision-First)

**Approach:** Each supported format is rendered to per-page or per-slide images by a format-specific renderer, then each image is passed to the Vision LLM to produce Markdown. Results are assembled in order with numbered HTML-comment page markers (`<!-- page N -->`) and returned as a single Markdown document. The markers are invisible in rendered Markdown but provide deterministic machine-parseable page provenance; legacy conversion caches using bare `---` separators remain readable but are not treated as paginated.

**Shared ingestion service:** `DocumentIngestion` owns renderer selection, vision-provider resolution, page/image transcription, canonical marker assembly, and vision token accounting. The local file tools and remote `web_fetch` documents/images all use it. Provider degradation is capability-based: configured VLM if `supportsVision`, then the primary LLM if it supports vision, then PDFBox text extraction for PDFs when enabled. A configured but non-vision VLM is skipped rather than treated as a fatal configuration.

**Remote documents:** `web_fetch` detects PDF/DOCX/PPTX responses and supported image responses (`image/png`, `image/jpeg`, `image/webp`, `image/gif`, `image/bmp`, `image/tiff`, or a supported image URL extension) and routes them through `DocumentIngestion`. User workspaces write recognized document URLs to `<workspace>/downloads/<filename>` behind a `downloads` permission grant in addition to the domain grant when the host is not already trusted; the Markdown sibling is written beside it. Folderless sessions receive an Agentica-owned temporary workspace under `AppDirs.stateDir/ephemeral-workspaces/<session-id>/`; its `downloads/` directory is created lazily on the first persisted document, including extensionless document URLs. Citations use the cached filename, e.g. `(downloads/report.pdf, page 8)` or `(downloads/note.png, page 1)`. Remote Markdown is marked as web-derived through a hidden sidecar beside the `.md` file, e.g. `downloads/report.md` plus `downloads/.report.md.provenance.json`. The sidecar contains `untrusted` and `sourceUrl`; `files_read` and `files_search` surface it as untrusted metadata. Only the filename is hidden, so the normal `downloads/` directory remains visible and the sidecar is skipped by workspace indexing/search. If no workspace exists at all, conversion falls back to a temporary directory and the files are deleted after the annotated content is returned.

**PDF text fallback:** When no vision-capable provider exists and the web-fetch setting permits it, PDFBox extracts text page by page and still emits canonical `<!-- page N -->` markers. Metadata records `conversion: text-layer`; pages without a text layer become `[Page N: no text layer]`. Page citations remain valid, but transcription fidelity is lower than the Vision-First path. DOCX/PPTX fail cleanly without a vision-capable provider.

**Citation attribution:** A fresh `<stem>.md` conversion sibling has one canonical citation target: the original `<stem>.pdf/.docx/.pptx` or supported image, whether the agent opened the source path or the Markdown sibling directly. When the conversion is canonically paginated, `PageAttribution` replaces machine markers with `[Page N · cite as: (<document>, page N)]` anchors in the model-visible rendering and ranges that begin mid-page start with `(-- continued from page N · cite as: (<document>, page N) --)`. Inline paginated reads also expose `cite_as: (<document>, page N)` plus a note to cite the original rather than the `.md` conversion; scratch-reference-only reads do not, because their pages are not visible. `files_search` maps hit line ranges through the same boundary map and renders the original document plus `page N` or `pages N-M` in the hit header, followed by a copy-ready `cite_as` line. Raw text-layer hits, stale or legacy caches, ambiguous source names, and scratch content receive no page attribution or `cite_as` template rather than a fabricated one; legacy caches may still use the canonical document name without page numbers. The system prompt requires natural inline composition — for example `Based on (Report.pdf, page 8), ...` or `As per (Report.pdf, page 7): ...` — and forbids separate citation sections, standalone citation lines, retry preamble, and `.md` citation targets. Provenance itself remains tool-supplied rather than prompt-inferred; verification feedback names the canonical source when the model cites a `.md` conversion.

**Citation verification:** `AgentLoop` maintains a session-scoped ledger of `(file, page)` pairs extracted from final model-visible `files_read`/`files_search` output. Inline page anchors and attributed search hits enter the ledger; scratch-reference-only output does not because the model cannot see that content. When the current turn receives paginated document evidence, the first final-answer draft is checked before persistence: at least one `(filename, page N)` or inclusive `(filename, pages N-M)` citation must resolve to ledger entries. Failure injects deterministic feedback and continues the turn, with at most two retries. Exhaustion deliberately fails open and records the `uncited` flag in persisted `AgentTurn` metadata; eval `questions.json` exposes the per-answer `uncited` flag and `summary.json` aggregates `uncitedCount` for measurement. Verification checks provenance membership only, never whether the cited page semantically supports the claim.

**Font bundling:** At startup, Agentica registers a set of bundled fonts (common web-safe families) with PDFBox and POI XSLF via their programmatic font registration APIs. This ensures consistent rendering quality across machines regardless of locally installed fonts.

### 3a. PDF — Apache PDFBox

**Library:** [Apache PDFBox](https://pdfbox.apache.org/) — JVM, Maven dependency, no user install required.

**Pipeline:**
1. `PDDocument.load(path)` — open PDF
2. `PDFRenderer.renderImageWithDPI(pageIndex, dpi=150)` → `BufferedImage` per page
3. Encode each image as PNG bytes (base64 for VLM call)
4. VLM prompt: "Convert this document page to Markdown, preserving headings, lists, tables, and captions."
5. Concatenate per-page Markdown with numbered `<!-- page N -->` markers
6. Write assembled Markdown to `<document>.md` (e.g., `report.pdf` → `report.md`) in the same directory as the source PDF

**Tools exposed:** `files.read_pdf_to_markdown`

### 3b. PPTX — Apache POI XSLF

**Library:** [Apache POI XSLF](https://poi.apache.org/) — JVM, Maven dependency, no user install required.

**Pipeline:**
1. `XMLSlideShow.open(path)` — load PPTX
2. For each slide: create `BufferedImage` at target DPI, call `slide.draw(Graphics2D)` → PNG bytes
3. VLM prompt: "Convert this presentation slide to Markdown. Capture title, bullet points, and any visible text."
4. Concatenate per-slide Markdown with numbered `<!-- page N -->` markers
5. Write assembled Markdown to `<document>.md` (e.g., `slides.pptx` → `slides.md`) in the same directory as the source PPTX

**Note:** POI XSLF is the same library used for in-place PPTX editing (§5d) — no extra dependency for either path.

**Tools exposed:** `files.read_pptx_to_markdown`

### 3c. DOCX — LibreOffice Headless

**Library:** LibreOffice headless — external binary, user must install. Used for rendering because DOCX page layout (complex pagination, tracked changes, embedded objects) is too complex for JVM-native reproduction at sufficient fidelity.

**Pipeline:**
1. `soffice --headless --convert-to png --outdir <tmp_dir> <input.docx>` → per-page PNG files
2. Read PNG files from temp directory in page order
3. VLM prompt: same page-to-Markdown prompt as PDF
4. Concatenate per-page Markdown with numbered `<!-- page N -->` markers
5. Write assembled Markdown to `<document>.md` (e.g., `report.docx` → `report.md`) in the same directory as the source DOCX

**Note:** LibreOffice is also used for DOCX→PDF output (§5a), making it dual-role: rendering input documents and converting output documents.

**Tools exposed:** `files.read_docx_to_markdown`

### 3d. Images — type-aware single-image ingestion

**Formats:** PNG, JPEG, WebP, GIF, BMP, and TIFF/TIF. WebP decoding uses the TwelveMonkeys ImageIO plugin because the JDK does not provide a WebP reader. All source types are re-encoded to PNG for the vision call.

**Normalization:** `ImageNormalizer` reads the original encoded bytes, applies EXIF orientation with an affine transform, rejects files above 10 MB or metadata dimensions above 50 MP before full decode, then downscales the longest side from the original decoded image. Alpha-bearing source images are flattened onto a white document background before PNG re-encoding. PDF page renders and source images share the resize implementation, so the image path never double-resamples an already resized classifier image.

**Type selection:** `files_read_image_to_markdown` accepts `image_type=auto` (default), `handwritten`, `printed`, `newspaper`, or `mixed`. Explicit types skip classification. In `auto` mode a 1200 px normalization is first sent with a one-word classifier prompt. `handwritten`, `printed`, `other`, and unrecognized answers reuse that normalization; `newspaper` and `mixed` are re-normalized from the original bytes at 1600 px. Classification failure deliberately falls back to the adaptive prompt at 1200 px rather than failing the conversion.

**Prompts:** handwritten, printed-document, newspaper, mixed, and adaptive prompts live in `ImageTranscription`. They preserve the source language/script verbatim (including Hindi, Devanagari, and Hinglish), use `[illegible]` rather than guessing, and mark handwritten additions in mixed pages. The newspaper prompt is column-aware and skips unrelated running matter; real-sample prompt and dimension tuning remains follow-up work.

**Output and cache:** successful conversion writes canonical single-page Markdown (`<!-- page 1 -->`) to `<stem>.md` beside the image. A hidden `.<stem>.md.meta.json` sidecar records the cache key: schema version, source mtime, vision model, prompt hash, requested type, detected type, and max dimension. Changing any key component invalidates the cache. Markdown and metadata writes are root-contained atomic replacements that reject symlink destinations; cache reuse additionally requires fresh, non-symlink, canonical single-page Markdown with searchable content. Empty output and transcription-failure placeholders are conversion failures rather than reusable cache entries. Output metadata includes `markdown_path`, `detected_type`, `max_dimension`, `pages=1`, `size`, and `cache_status`; the body directs the model to `files_read path="<stem>.md"`. Images have no text layer, so there is no `enrich_images=false` mode.

**Tool exposed:** `files_read_image_to_markdown path="notes.jpg" image_type=handwritten`

---

## 4. Vision LLM (VLM) Pipeline

The VLM step is the core of ingestion for office formats and source images — it is not optional post-processing. It is the primary mechanism for extracting semantic content from rendered images.

**Separate VLM configuration:** The VLM used for page transcription is configured independently from the primary chat LLM (Settings → VLM tab). This allows using a fast, cost-effective hosted VLM (e.g. GPT-4o, Claude) for vision tasks while keeping a local LLM for chat. When no VLM is configured, the primary LLM provider is used as a fallback (it must support vision).

**Requirements:**
- The configured VLM (or fallback LLM) must support multimodal (image + text) input.
- If neither VLM nor LLM supports vision, the tool returns a structured error with a clear message (e.g. "Vision LLM required for document ingestion; configure a VLM in Settings → VLM tab").
- There is no text-only fallback for ingestion.

**Markdown caching:** Each `read_*_to_markdown` tool writes the assembled Markdown to `<document>.md` (e.g., `report.pdf` → `report.md`) in the same directory as the source file. On subsequent calls, the tool compares the source file's last-modified timestamp against the cached `.md` file. If the source is newer, the Markdown is regenerated; otherwise the cached file is reused. This avoids redundant VLM calls across sessions and makes the content available for `files.read`, `files.search`, and future BM25/vector search. Because the tool writes a file to the user's workspace, it is **permission-gated** like `files.write` — the write target is always in the same directory as the source file, so a "Allow for session" grant on the first conversion covers all subsequent ones.

**Token accounting:** Every vision call reports usage, including the extra one-word image classifier call in `image_type=auto`. `LLMProvider.completeVision` returns a `VisionResult` carrying the Markdown plus optional `promptTokens`/`completionTokens`, `latencyMs`, and the provider `finishReason`; counts are `None` when the provider omits its usage block (some local servers do not account for image tokens). `PageVisionTranscriber.transcribePages` reports each page through its `onPageResult` callback on the collecting thread, and the `read_*_to_markdown` tools persist vision rows via `TokenAccounting.record` with `kind='vision'` and `tool` set to the tool name. Image classifier calls use the same kind/tool with `classifier` as their trace detail. A `finish_reason` of `length` marks a truncated transcription, which otherwise looks like a poor-quality transcription in scoring. The `VLMCompareTest` sweep records the same per-page data plus per-combination totals and truncation counts in its `results.json` artifacts.

**Opt-out:** Pass `enrich_images=false` to skip the VLM for office documents and receive a Markdown document with `[page N: vision enrichment skipped]` placeholders. Useful for confirming file accessibility or counting pages before committing to a full ingestion pass. This opt-out does not apply to source images because they have no text layer.

**Prompt:** A single shared system prompt is used for all formats. It instructs the model to preserve headings, lists, tables, inline code, captions, and alt-text for embedded images. Slide-specific variants are minimal overrides on top of this shared base.

### 4a. Known issues

- **Chart-dense tables lose rows and misread labels (confirmed 2026-12-09).** In the
  nifty-50-whitepaper-2024 transcription, Exhibit 17 (a bimonthly Mar/May/Jul/Sep/Nov/Jan
  series) lost four rows (Mar-23, Nov-23, Jan-24, Mar-24) and the final row was misread as
  `Nov-24` where the original chart almost certainly says `Mar-24`. Errors of this kind are
  invisible without diffing the Markdown against the source document, and they propagate
  silently: agent answers cite the corrupted row faithfully, and any downstream consumer of
  the Markdown — including evidence-grounded eval judging — treats the error as document
  truth. Eval verdicts on chart-heavy documents are therefore bounded by transcription
  fidelity, not judge quality. Dense financial tables at 6–7 pt fonts are the known fragile
  zone (see `serving_optimization.md`, document conversion caveat); consider sweeping
  `maxImageDimension` 1600–2000 via `VLMCompareTest` when a document matters for evaluation.

---

## 5. Output Rendering

### 5a. Free-Form Generation (LibreOffice)

**Use case:** AI-generated documents where formatting is generic — reports, summaries, analyses.

**Pipeline:** AI produces Markdown → LibreOffice headless converts to target format.

| Target | Command |
|--------|---------|
| DOCX | `soffice --headless --convert-to docx input.md` |
| PDF | `soffice --headless --convert-to pdf input.md` |

LibreOffice is already required for DOCX rendering (§3c), so no additional system dependency is introduced here.

**SVG support:** If the agent generates SVG images as part of a document, they can be referenced from Markdown/HTML and LibreOffice will render them correctly during conversion. For the docx4j/POI direct-embedding path, SVGs should be rasterized to PNG first using Apache Batik (JVM library, Maven dependency — add when needed).

**Tools exposed:**
- `files.write_markdown` — write raw Markdown to disk
- `files.markdown_to_docx` — Markdown → DOCX via LibreOffice headless
- `files.markdown_to_pdf` — Markdown → PDF via LibreOffice headless

### 5b. Template-Based DOCX Generation (docx4j)

**Use case:** Branded/corporate documents that must conform to a specific visual design — job descriptions, project proposals, quarterly reports.

**Mechanism:**
- Templates are `.docx` files stored in the workspace (e.g. `templates/jd_template.docx`)
- Templates use content-control placeholders (structured document tags) or `{{key}}` text markers
- The agent generates structured content (section by section) as Markdown or JSON
- Agentica maps the AI-generated content to placeholder keys and fills the template using docx4j
- The filled `.docx` is written to disk; optionally converted to PDF via LibreOffice

**Tools exposed:**
- `files.list_templates` — list available `.docx` templates in workspace
- `files.fill_template` — fill a named template with AI-generated content keyed by placeholder

### 5c. In-Place DOCX Editing (docx4j)

**Use case:** Editing specific sections of an *existing* DOCX without touching its styles, images, headers/footers, or surrounding content. This is the round-trip editing path.

**Why Pandoc cannot be used here:** Pandoc DOCX → MD → DOCX destroys styles, custom fonts, tracked changes, embedded images, and table formatting. Any round-trip through Markdown is destructive. docx4j operates directly on OOXML and only touches what it needs to.

**Dual-layer pattern:**
1. `files.read_docx_to_markdown` → VLM → Markdown persisted as `<document>.md` *(agent reads and reasons — this path is read-only)*
2. Agent identifies which section(s) need changing and produces new content
3. `files.edit_docx` → docx4j:
   - Locate target paragraph block using one of three strategies (in order of preference):
     1. **Named SDT (Structured Document Tag):** find by `<w:sdtPr><w:tag w:val="..."/>` — most reliable; requires template authored with named content controls (stable anchor)
     2. **Heading text match:** find `<w:pStyle val="HeadingN">` paragraph whose text matches the section name, then replace the paragraph block between that heading and the next same-or-higher heading (stable anchor)
     3. **Proximity match:** plain text search within a paragraph range — last resort, less precise
   - For each matched paragraph run: replace text content; copy `<w:rPr>` (font, size, bold, colour) from the first existing run of the paragraph to all newly inserted runs, preserving visual style
   - Save to original path or a new output path

**Stable anchors:** Real-world documents often lack named SDTs or headings that match section names reliably. When no anchor is found, the tool returns a structured error listing what it attempted rather than making a best-guess replacement. The agent can then ask the user to add an anchor to the template.

**Inline formatting:** A thin Markdown-to-runs converter handles paragraph-level inline formatting (`**bold**` → `<w:b>`, `*italic*` → `<w:i>`, plain text → unstyled run). Complex Markdown (tables, code blocks, images) is not supported in-place; use `files.fill_template` or `files.markdown_to_docx` for those.

**Tools exposed:**
- `files.edit_docx path=... section="..." content="..."` — replace a single named section
- `files.patch_docx path=... patches=[{section, content}, ...]` — replace multiple sections in one docx4j pass; more efficient than sequential single edits

### 5d. PPTX Editing and Generation (Apache POI XSLF)

**Read:** Available from Stage B via the Vision-First pipeline (`files.read_pptx_to_markdown`). POI XSLF dependency is already present from ingestion — no additional install.

**In-place edit:** Open existing `.pptx` with POI XSLF; find shape by slide index + shape name/title; replace `XSLFTextRun` content; save back. Same dual-layer principle as DOCX editing — Vision LLM for reasoning, POI for writing.

**Generate new:** Accept slide structure from agent (title, bullet content per slide); generate `.pptx` from scratch via POI XSLF.

Both are deferred until the DOCX pipeline (Stages C–D) is stable. Tool surface: `files.edit_pptx`, `files.write_pptx`.

---

## 6. External Dependencies

| Dependency | Role | Install Required By User |
|------------|------|--------------------------|
| Apache PDFBox | PDF page rendering (JVM library) | No — Maven dependency |
| Apache POI XSLF | PPTX slide rendering + in-place editing (JVM library) | No — Maven dependency |
| LibreOffice | DOCX rendering (input) + Markdown/DOCX → DOCX/PDF (output) | Yes — system package |
| docx4j | DOCX template filling + in-place OOXML editing (JVM library) | No — Maven dependency |
| Apache Batik | SVG → PNG rasterization for docx4j/POI embedding (JVM library) | No — Maven dependency (add when needed) |
| TwelveMonkeys ImageIO WebP | WebP source-image decoding through Java ImageIO | No — Maven dependency |
| Vision LLM (VLM) | Document/source image → Markdown (core ingestion); separately configurable from chat LLM | Depends on provider config (Settings → VLM tab) |

**Detection:** At startup and on first use, Agentica checks for the `soffice` binary. Detection results are cached and surfaced in a `deps.check` tool and in the Settings UI. Missing LibreOffice degrades gracefully per-feature (DOCX read and all output generation) rather than failing the whole application. JVM libraries (PDFBox, POI XSLF, docx4j, Batik) are always available as Maven dependencies — no detection needed.

---

## 7. Key Design Decisions

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Document ingestion | Vision-First (PDFBox / POI XSLF / LibreOffice / source images → Vision LLM) | Eliminates Python/Docling subprocess; pure JVM for PDF, PPTX, and images; reuses the Vision LLM already configured in the agent |
| PDF renderer | Apache PDFBox | JVM-native, no external install, mature Apache library; robust page-to-image rendering |
| PPTX renderer | Apache POI XSLF | Same library used for writing — shared dependency; `slide.draw(Graphics2D)` API is straightforward |
| DOCX renderer | LibreOffice headless | DOCX page layout is too complex for JVM-native rendering at sufficient fidelity; LibreOffice already required for PDF output |
| Font bundling | Programmatic registration at startup | Ensures consistent rendering across machines without relying on locally installed fonts |
| Canonical format | Markdown | Natural for LLMs; works for RAG, editing, prompting, and rendering |
| Free-form output | LibreOffice headless | Already required for DOCX rendering; eliminates Pandoc as a second mandatory system install |
| Template output | docx4j | Programmatic control over DOCX structure; enterprise template fidelity |
| Round-trip editing | docx4j in-place OOXML manipulation | Pandoc DOCX→MD→DOCX destroys styles, images, tracked changes; docx4j preserves `<w:rPr>` and surrounding structure |
| Stable anchors | SDT tags > heading text > proximity | Preference order ensures most reliable anchor is tried first; fail explicitly when no anchor found rather than making unreliable replacements |
| Read layer vs write layer | Strictly separated (Vision LLM reads, docx4j/POI writes) | Prevents round-trip through Markdown for existing documents; Markdown is always read-only for existing content |
| DOCX → PDF | LibreOffice headless | Highest fidelity for complex DOCX layouts; no vendor lock-in |
| VLM configuration | Separate from chat LLM (Settings → VLM tab) | Allows fast hosted VLM for vision while keeping local LLM for chat; falls back to primary LLM when not configured |
| Markdown caching | Persist `<document>.md` alongside source (e.g., `report.pdf` → `report.md`); reuse if source not modified | Avoids redundant VLM calls across sessions; enables `files.read`/`files.search`/BM25/vector search on document content |
| Scratchpad routing | Existing `SessionScratchpad` | Large document content (>15,000 chars) stored as `$scratch/` refs; consistent with other tools |
| PPTX write/edit | Deferred (POI XSLF) | POI already present from ingestion; write complexity justified only after DOCX pipeline is proven |

---

## 8. Implementation Stages

See [tasklist.md](tasklist.md) Phase 3 — Document Tools for the detailed task breakdown.

**Stage A** — External dependency detection, graceful degradation, and font initialization  
**Stage B** — Vision-First document ingestion (`files.read_pdf_to_markdown`, `files.read_docx_to_markdown`, `files.read_pptx_to_markdown`)  
**Stage C** — Free-form generation (`files.write_markdown`, `files.markdown_to_docx`, `files.markdown_to_pdf`)  
**Stage D** — Template-based generation + in-place editing via docx4j (`files.list_templates`, `files.fill_template`, `files.edit_docx`, `files.patch_docx`)  
**Stage E** — PPTX in-place editing and generation via Apache POI XSLF (`files.edit_pptx`, `files.write_pptx` — deferred)  
**Stage F** — Integration tests across all stages  
