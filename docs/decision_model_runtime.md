# Decision Model Runtime and Evaluation

> Status: AG-63 research spike. The JVM runtime and benchmark tooling exist, but
> no decision model is wired into Agentica's production control flow. Results below
> are exploratory, not a deployment gate. The benchmark/extractor and additional
> parity fixtures are still under review in the working tree; do not assume they
> are available on the base branch.

---

## 1. Overview

Agentica is investigating an in-process, CPU-run decision model for bounded
judgments: whether an answer passes an evaluation, whether retrieval should
continue, which corpus or next action to choose, and whether context should be
compacted. A decision model returns probabilities over caller-supplied options;
it does not generate the answer or replace the agent LLM. The intended benefit
is a local, comparatively cheap control signal, but only if its *real-task*
errors, calibration, latency, and licensing meet the needs of the particular
decision point.

**Working choice:** `decima-base-clean-int8` is the leading **shadow-mode
candidate**, not an approved production judge. It is the strongest of the
license-conscious candidates on our small Agentica-specific corpus (23/31),
has no observed choice-order flips, and has a vendor-disclosed training set
without non-commercial datasets. Its 428/992 exact matches on our SO-Arena
subset, substantial input truncation, and CPU latency rule out a broader
"general decision model works out of the box" claim. Keep the LLM judge and
existing deterministic checks authoritative until representative, labeled
shadow data supports a narrower handoff.

---

## 2. State of the Art

### 2.1 Models and trade-offs

System One / typed-decision systems accept a state, a question, and candidate
answers (often `choice`, yes/no `noul`, or ordered `score`). Jev's hosted
offering motivates the general-decision hypothesis, but that capability should
not be imputed to smaller open-weight models. Large decoder-based systems can
be more capable on unfamiliar decisions, at a very different memory, latency,
and deployment cost.

| Candidate | Implementation or backbone | Role in this study |
|---|---|---|
| Julia-1.5 | Marker-based encoder, exported to ONNX | Small local baseline; sensitive to option presentation off distribution |
| decima-small | 122M, multilingual-e5-small encoder + late-interaction scorer | Fast local baseline; option-independent scoring |
| decima-base | 321M, mmBERT-base + late-interaction scorer | Same-family larger-backbone comparison; training-data licensing concern |
| decima-base-clean | 321M, mmBERT-base + late-interaction scorer | License-conscious larger-backbone candidate |
| Classic Laya | 421M-class typed-decision model | External speed/reliability reference, **not run** in this JVM bake-off |

The decima variants share the scorer design and ONNX input/output contract,
not the same encoder weights or tokenizer. `decima-base-clean` is **not**
`decima-small` with a dataset removed: it uses mmBERT-base rather than
multilingual-e5-small. The vendor positions small as the speed tier and base
as the larger sibling. mmBERT's base model supports longer contexts as a
backbone, but the evaluated base and base-clean *decima configurations* still
budget only 512 state tokens. Other decima variants have different budgets.
There is no published generic mmBERT-small decima choice/noul/score checkpoint
in this comparison: `decima-guard-small` and `decima-pii` are task-specific
models, not drop-in general decision models.

The vendor does not attribute its backbone change to a demonstrated
e5-small failure: its model card calls base a *larger sibling* and keeps
small as the low-latency choice. mmBERT offers a different pretraining
recipe, larger capacity, and a longer-context backbone useful to the
agent/guard family. Those are plausible design motivations, **not**
an experimentally isolated explanation for our accuracy difference.
Training an e5-small version only on license-cleared data is technically
possible but no such general-purpose checkpoint is published here.

### 2.2 Benchmarks and what they measure

- [JevBench](https://benchmarkheaven.com/jev-models) compares typed decisions,
  calibration, speed, and cost. Read its Intelligence and Calibration axes
  separately: its Capability is their arithmetic mean, so a high Capability
  can coexist with weak decision accuracy. Its reported latency is not
  measured on our JVM/CPU pipeline.
- [SO-Arena](https://lichenlillc.github.io/SO-Arena/) has 2,919 tasks across
  11 domains, difficulty tiers, and separate option-order and missing-answer
  reliability checks. Its official leaderboard is a **1,232-task,
  equal-domain-weighted panel**, not raw accuracy over all rows. We use selected
  static items only, not its official evaluator.
- [SLCMB](https://supersoniclabs.ai/slcmb/) emphasizes typed decisions and
  option-order robustness. Its results are useful context but are not a
  substitute for Agentica-labeled data.

Classic Laya is an illustrative speed/capability trade-off: SO-Arena's
published fast inference is measured under its own GPU serving conditions,
and its missing-answer/order reliability is weak. That finding motivated
looking beyond raw latency, **not** dropping a Laya ONNX file into the
Julia profile or attributing newer Laya systems' scores to classic Laya.

Published latency and capability figures depend on serving stack, hardware,
task mix, and scoring protocol. None of the numbers in this document should
be plotted as a SO-Arena or JevBench leaderboard entry.

---

## 3. Runtime and Correctness

The public [DecisionModel API](../backend/src/main/scala/agentica/decisionModel/DecisionModel.scala)
accepts `DecisionRequest(kind, state, question, options)` with 2-20 options
and returns probabilities keyed by stable option ID, winner, optional expected
score level, state-truncation flag, model ID, and latency. `noul` requires
`false` and `true` IDs and is internally rendered false-first; score rubric
order is semantic. The model folder's `model.json` selects an explicit
[profile](../backend/src/main/scala/agentica/decisionModel/DecisionModelProfile.scala):

1. [JuliaMarkerProfile](../backend/src/main/scala/agentica/decisionModel/JuliaMarkerProfile.scala)
   renders marker-oriented inputs and runs a single exported ONNX graph.
2. [DecimaLateInteractionProfile](../backend/src/main/scala/agentica/decisionModel/DecimaLateInteractionProfile.scala)
   tokenizes the state and each choice separately, runs a shared encoder and
   a late-interaction scorer, and applies the configured temperature and
   per-kind head. Option independence gives order stability by construction.

All inference is in the JVM through ONNX Runtime and DJL tokenizers. Python
is **offline tooling** for export, fixture generation, and benchmark
extraction, not a runtime or Maven-test requirement. Its development
dependencies are listed in
[requirements.txt](../backend/src/main/python/requirements.txt).
Model artifacts are machine-local under `AppDirs.modelsDir`, not committed.

Parity is a separate gate from capability. Self-generated references initially
missed Julia's production-runtime temperature scaling: argmax could still be
right while probabilities were wrong. Independent vendor fixtures exposed the
error. Julia vendor-reference tests and decima Python-runtime parity tests
now exercise the actual serialization and probability path; the latter test
small, base-clean, and base across choice, noul, score, and edge cases with
maximum probability difference below 0.02 on the tested fixtures. A matching
ONNX tensor signature alone is **not** evidence of behavioral parity.
See [JuliaVendorReferenceTest](../backend/src/test/scala/agentica/decisionModel/JuliaVendorReferenceTest.scala)
and [DecimaONNXParityTest](../backend/src/test/scala/agentica/decisionModel/DecimaONNXParityTest.scala).

**Important behavioral difference:** the vendor's decima serving path rejects
over-budget states; our profile truncates the state and reports `truncated`.
The bake-off still scores those predictions. This is useful for exploring a
failure mode, but not vendor-serving parity for long inputs and not a safe
production policy for consequential judgments.

---

## 4. Experiments

The reusable [DecisionBakeoffMain](../backend/src/test/scala/agentica/decisionModel/DecisionBakeoffMain.scala)
runs any set of model folders over a corpus-shaped JSON fixture. It records
exact-match accuracy per family, mean probability of the gold option
(`mean p(gold)`), one cyclic option-rotation trial per **choice** item, model
reported state truncation, and per-request p50/p95 latency after two warmups.
Neither `noul` nor ordered `score` is rotated. This is **one** rotation, not a
comprehensive permutation reliability test; no missing-answer/null probe has
been run.

| Corpus | Cases and preparation | What it can answer |
|---|---|---|
| [Agentica corpus](../backend/src/test/resources/decisionModel/corpus.json) | 31 hand-written, single-label cases: eval pass/fail (10), retrieval stopping/routing (10), compaction (11) | Early indication of task fit, not real-workload accuracy |
| [Decima vendor sample](../backend/src/test/resources/decisionModel/vendor-decima-bench.json) | 75 items: 25 each of AG News, XNLI, SST-5; identical items/options across models | Cross-model classification check, not an independent generalization test |
| SO-Arena v1.0-paper subset | 992 converted static cases from intent, retrieval, verification, and 50 sentiment items; generated locally by [extract_so_arena.py](../backend/src/main/python/onnx/extract_so_arena.py) from `inputs.jsonl` and `answers.jsonl` at the pinned archive revision `73993a4e` | Broader, heterogeneous stress test, **not** an official SO-Arena score |

The SO-Arena extraction includes easy, medium, and hard tiers (not only
hard). It drops options over 20 without replacing distractors, omits
numeric `robot_obs` verification states, and maps yes/no targets to
false-first. For intent medium/hard, **each source row contributes up to
two correlated binary component decisions**, the first positive and first
negative; the 200 cases in each tier are not 200 independent source tasks.
Sentiment is 25 score cases plus the first 25 eligible choice cases, **not
the literal first 50 rows** (those were all score-type). Several first-choice
rows with 28 options are omitted by the cap. Mixed source licenses and
canaries are another reason not to publish the generated multi-MB fixture;
the extractor and aggregate results are the reproducible interface.

---

## 5. Results

Counts below are exact-match decisions from the JVM bake-off, not official
vendor or SO-Arena scores. Model IDs are `julia-1.5`, `decima-small-int8`,
`decima-base-clean-int8`, and `decima-base-int8` respectively.

### 5.1 Agentica corpus (31)

| Family | Julia | Small | Base-clean | Base |
|---|---:|---:|---:|---:|
| Eval pass/fail | 7/10 | 4/10 | **9/10** | 9/10 |
| Retrieval stopping/routing | 5/10 | 6/10 | **7/10** | 6/10 |
| Compaction | 3/11 | 3/11 | **7/11** | 6/11 |
| **Total** | **15/31 (48%)** | **13/31 (42%)** | **23/31 (74%)** | **21/31 (68%)** |
| Mean p(gold) | 0.477 | 0.458 | 0.648 | 0.594 |
| Choice flips | 3/11 | 0/11 | 0/11 | 0/11 |
| p50 latency | 121 ms | 274 ms | 514 ms | 671 ms |

Within this exploratory, paired 31-item set, base-clean beats small on
12 cases small misses while small beats base-clean on two (exact two-sided
McNemar p=0.013). Against Julia the discordance is 10 vs two (p=0.039).
These are **post-selection exploratory statistics**, not confirmatory
significance or a population accuracy estimate. The gap is concentrated
in `choice` (base-clean 6/11 vs small 2/11); `noul` is 13/15 vs 11/15,
and score has only five items. Cases are constructed by us and share
templates and assumptions.

The base vs base-clean comparison (21/31 vs 23/31) supports testing the
larger mmBERT family on Agentica decisions without NC-licensed training
data. It does **not** isolate or prove a backbone-only causal effect:
training sets, model capacity, tokenization, and other recipe details differ
between small and base, and 31 items cannot establish parity of base and
base-clean on real inputs.

### 5.2 Decima vendor sample (75)

| Suite | Julia | Small | Base-clean | Base |
|---|---:|---:|---:|---:|
| AG News | 16/25 | 23/25 | 15/25 | 21/25 |
| XNLI | 8/25 | 20/25 | 20/25 | 23/25 |
| SST-5 | 7/25 | 10/25 | 5/25 | 14/25 |
| **Total** | **31/75 (41%)** | **53/75 (71%)** | **40/75 (53%)** | **58/75 (77%)** |
| Mean p(gold) | 0.419 | 0.607 | 0.491 | 0.651 |
| Choice flips | 5/50 | 0/50 | 0/50 | 0/50 |
| p50 latency | 106 ms | 196 ms | 419 ms | 782 ms |

These are tiny samples of classification benchmarks, with possible
train-split familiarity for the non-clean decima variants; decima's
disclosures mention XNLI/MNLI and other public classification splits.
Avoid claiming any particular **test item** was memorized. Base-clean
still obtains 20/25 on this XNLI slice, but 25 items do not validate a
general zero-shot NLI capability. These results do not overturn the
Agentica-corpus result or select the production model.

### 5.3 SO-Arena subset (992)

| Family/tier | Julia | Small | Base-clean | Base |
|---|---:|---:|---:|---:|
| Intent easy (100) | 71 | 74 | 75 | 76 |
| Intent medium (200 binary components) | 100 | 104 | 90 | 104 |
| Intent hard (200 binary components) | 93 | 127 | 67 | 115 |
| Retrieval easy (100) | 48 | 54 | 53 | 57 |
| Retrieval medium (100) | 45 | 50 | 50 | 44 |
| Retrieval hard (100) | 20 | 25 | 22 | 27 |
| Verification easy (69) | 32 | 33 | 36 | 34 |
| Verification medium (53) | 13 | 14 | 11 | 12 |
| Verification hard (20) | 6 | 4 | 6 | 4 |
| Sentiment (50) | 25 | 26 | 18 | 31 |
| **Total exact matches** | **453/992 (46%)** | **511/992 (52%)** | **428/992 (43%)** | **504/992 (51%)** |
| Mean p(gold) | 0.453 | 0.473 | 0.455 | 0.486 |
| Choice flips | 55/174 | 0/174 | 0/174 | 0/174 |
| Truncated states | 278/992 | 377/992 | 346/992 | 346/992 |
| p50 / p95 latency | 547 / 2664 ms | 740 / 2343 ms | 1895 / 4054 ms | 1337 / 2855 ms |

The rows are *counts correct*, not percentages (denominators in the first
column). SO-Arena's retrieval tasks are relevance/reranking or ordinal
grading, not identical to our retrieval **stop/route** tasks. Verification
includes proxy tasks unlike Agentica's evaluation judgments. The mixed
binary, multi-choice, and ordinal items have different chance levels;
there is no meaningful single "50% chance" baseline for the 992. In
particular, retrieval hard includes ordinal scores: exact match gives
no adjacent-grade credit, whereas the official evaluator can. Do not
label every retrieval or verification result "at chance" without a
matched per-kind baseline. Base-clean's weak intent-hard result is
especially notable, but component selection and dataset differences
preclude generalizing it to Agentica routing.

**No leaderboard comparison:** the official SO-Arena panel includes
other domains, weights domains equally, uses its own credit rules, and
reports separate order stability and null discrimination. Our item
selection, transformed questions, truncation policy, and single
rotation differ; the aggregate 43-52% here is not an SO-Arena
Capability or Reliability score.

### 5.4 Latency and confidence

The evaluated mmBERT-base encoder is substantially larger than the
e5-small encoder (approximately 321M vs 122M total parameters); larger
compute and different tokenization make slower inference plausible.
These p50s are from **separate runs on one workstation**, with different
input lengths, option counts, warmup effects, and potentially changing
CPU load. Base-clean and base share an encoder family yet reverse
relative p50 on some corpora. Do not attribute a measured latency
ratio solely to parameter count or call these numbers a controlled
throughput benchmark. Re-benchmark interleaved models on production
hardware before adding a synchronous gate.

Mean p(gold) is an aggregate probability assigned to the reference
option, **not** expected calibration error (ECE), reliability under
abstention, or proof that a 0.8 prediction is right 80% of the time.
Measure reliability diagrams, ECE/Brier/log loss, false-positive and
false-stop costs, and thresholds on held-out real data.

---

## 6. Decisions and Risks

1. **Keep `decima-base-clean-int8` as the provisional shadow candidate.**
   It leads our constructed Agentica set and avoids the vendor's
   disclosed non-commercial training-data sets. This is a research
   choice, not authorization to replace the LLM judge or automate
   safety-critical decisions.
2. **Keep decima-small and Julia as baselines; retain decima-base as
   an ablation only.** The base family shares a scorer contract with
   small but not the same encoder or training provenance. Reconsider
   selection if real-data metrics disagree with the 31-case set.
3. **Treat model license and training provenance separately.** Decima
   artifacts are labeled Apache-2.0, but small/base (and
   base-derived agent) disclose non-commercial source datasets.
   Base-clean explicitly excludes such datasets, per its model card.
   Whether source-data restrictions attach to weights is legally
   unsettled; this is a conservative engineering choice, not legal
   advice. Verify the exact pinned artifact, upstream base license,
   and provenance before redistribution/commercial shipping.
4. **Do not silently act on truncated states.** The JVM currently
   exposes a truncation flag; upstream decima serving rejects such
   requests. Any production path must fail, summarize/window with
   validation, or escalate to the LLM instead of trusting the cut-off
   prediction.
5. **No generic mmBERT-small model is available to drop in.**
   Training one would require its own data provenance, calibration,
   export, and independent parity/capability evaluation. There is no
   current latency requirement that justifies starting that project.

---

## 7. Planned Integration Scope and Fit Assessment

AG-19 defines the decision model as the memory control plane (write path, read
path) plus bounded eval judgments. The assessment below is a **pre-implementation
judgment from the evidence in §5**, not a test result. It deliberately narrows
AG-19's "control plane" framing to what the current evidence supports.

| Decision point | Ticket | Shape | Placement | Evidence we have | Verdict |
|---|---|---|---|---|---|
| Eval pass/fail + rubric score | AG-64 (also AG-28) | `noul`, `score` | Batch/async judge seam | 9/10 eval family; 13/15 `noul`; 4/5 `score` | **Strongest fit — start here** |
| Completion verification | AG-58 | `noul`, advisory | Turn end | Same `noul` evidence | Plausible as an advisory tier behind deterministic checks |
| Adaptive retrieval stopping | AG-65 | `noul`/`choice` | Per retrieval round | 7/10 `retrieval_stopping` | Promising, unproven — shadow before gating |
| Corpus routing | AG-65 | `choice` | Per round | Failed both routing cases (0/2); SO-Arena intent-hard 34% | **Weak/negative — needs its own corpus** |
| Chunk relevance pruning | AG-59 | per-chunk binary | Per chunk, high volume | SO-Arena retrieval 53/50/22%; no query+chunk test | **No supporting evidence — do not build the gate yet** |
| Compaction trigger + candidate choice | AG-19/57 | `score` + `choice` | Per turn | 7/11 family; 2/2 candidate/strategy choice; 4 misses | Mixed; the trigger is already mostly deterministic |
| Fact add/update/invalidate/skip | AG-19 (via AG-49) | `choice`, NLI-ish | Per extracted fact | Failed both conflict/duplicate cases (0/2) | **Negative — defer to memory phase** |
| No-actionable-delta (scheduled) | AG-61 | `noul` | Background | No direct test; binary `noul` is the best-supported shape | Blocked on AG-50; revisit with memory work |
| Skill patch accept/rollback | AG-53 | `choice` over long diffs | Offline | None; long input | Low; keep the eval-harness gate |
| Steer vs queue mid-turn message | AG-30 (not planned) | — | — | None | Not a decision-model use; the deterministic boundary suffices |

**Cross-cutting constraints that override per-decision verdicts**

1. **The 512-token state budget hits exactly the high-value decisions.** AG-59
   (query + chunk), AG-64 (full eval answers), AG-49 (transcripts) and AG-53
   (diffs) all exceed it; we already observe 35% truncation on SO-Arena. Any
   long-input consumer needs a summarize/window-with-validation path or a
   longer-context model before its accuracy numbers mean anything.
2. **Latency placement differs by consumer.** Acceptable for shadow mode,
   batch eval, and background checks; marginal for per-chunk gates (AG-59) and
   tight per-tool-call loops.
3. **Calibration is unmeasured.** Every planned gate thresholds probabilities,
   so ECE/reliability on real data must precede promotion.
4. **Two planned shapes are untested.** Neither pairwise relevance
   (query, chunk) nor fact conflict (fact, fact) appears in the current corpus;
   concluding fitness for AG-59/AG-49 from today's numbers would be extrapolation.

**Recommended sequencing.** AG-64 shadow judge → long-state experiment →
AG-65 adaptive stopping (shadow) → dedicated chunk-relevance and fact-conflict
corpora → only then AG-59 and write-path gating → memory work (AG-49/57/50/61).
AG-61 arrives with prospective memory (AG-50), not before.

---

## 8. Future Work and Exit Criteria

1. **AG-64: shadow on real Agentica decisions.** Record model/version,
   full request (subject to privacy policy), token counts/truncation,
   probabilities, latency, LLM-judge verdict, and later human-adjudicated
   outcome. Keep the existing judge authoritative; log decisions
   asynchronously where possible. Stratify by decision family and
   difficulty, not one aggregate accuracy.
2. **Build a held-out, independently labeled corpus.** Include
   disagreement and borderline cases, multiple annotators for ambiguous
   judgments, and high-cost false-pass/false-stop examples. Establish
   baselines by kind and option count; avoid tuning the model or prompt
   on the final evaluation slice.
3. **Test operational reliability.** Measure calibration, thresholded
   coverage/error trade-offs, option-order permutations, absent-gold
   (null) behavior, long-state fallback, and cost-weighted failure
   rates. Compare an LLM judge baseline on the **same** requests.
   Define a task-specific acceptance threshold before enabling any
   automated path.
4. **Re-benchmark on target hardware.** Control ORT threads, CPU
   contention, model order, warmup, request size and options; report
   p50/p95 and memory footprint by family and kind. Determine whether
   ~0.5 s short-input and ~1.9 s SO-Arena p50 for base-clean matter
   for the proposed asynchronous vs synchronous placements.
5. **If real data expose a quality or latency bottleneck, scope training
   under AG-65.** Compare license-clean mmBERT-small and base-clean
   under controlled training/eval splits, including a with/without
   Agentica-label ablation if sufficient shadow data exist. This is a
   **training project**, not an available model switch; verify training
   data rights and preserve independent reference-runtime and JVM
   probability parity after export.
6. **If external benchmark comparability matters, use the official
   SO-Arena evaluator** behind a protocol adapter and its licensed
   pinned release, rather than treating these converted-item results
   as leaderboard scores.

The go/no-go for production is **per decision point**: validated
false-pass/false-stop costs and abstention coverage on real data,
acceptable latency and memory on deployment hardware, clean artifact
provenance, explicit long-state handling, and a tested LLM fallback.

Sequencing follows §7: prove the binary short-context judgments first, and do
not start write-path gating before the fact-conflict corpus exists.

---

## 9. Reproduction and References

### 9.1 Evaluating a new candidate model

The harness is model-agnostic; adding a candidate is a fixture-and-config
exercise as long as it fits an existing profile contract. The field moves
fast, so expect to repeat this.

**Step 0 — feasibility gate (cheap, do first).** Skip candidates that fail
any of: free-text options with a typed probability distribution over
`choice`/`noul`/`score`; single-pass ONNX-exportable graph; Java-reachable
preprocessing (HF `tokenizer.json`, no exotic input towers); discoverable
tensor contract via the vendor's shipped inference code; CPU-viable size
(order of 0.5B parameters or less for interactive use); acceptable license
**and** training-data provenance (§6 item 3 — artifact license is not
provenance).

**Step 1 — install artifacts.** Create a folder under `AppDirs.modelsDir`
(`~/.local/share/Agentica/models/<name>/`) with the ONNX export, the HF
tokenizer, and a `model.json` descriptor selecting the profile:

- decima family: `encoder.onnx`, `scorer.onnx`, the vendor's `decima.json`,
  `tokenizer/tokenizer.json`, and `model.json` =
  `{"profile": "decima-late-interaction", "modelId": "<name>"}`.
  Prefer the vendor's pre-quantized int8 export for CPU latency.
- Julia family: `model.onnx`, `tokenizer.json`, and `model.json` with
  `"profile": "julia-marker"` plus `maxLength`/`headLength`.
- A candidate with a different tensor contract needs a new
  `DecisionModelProfile` implementation registered in `DecisionModel.load`
  first; everything below still applies unchanged.

**Step 2 — generate reference fixtures with the vendor's own runtime.**
Never derive references from our implementation — the fixtures exist to
catch *our* divergence:

```bash
python backend/src/main/python/onnx/gen_parity_decima.py \
  <vendor-repo-clone> <model-artifact-dir> <output.json>
```

For decima models the vendor clone is the `decima` repository (kept locally
at `~/.local/share/Agentica/models/decima-pkg`). The generator covers all
three kinds including unicode input and 3/5-level score cases. Commit the
fixture under `backend/src/test/resources/decisionModel/`. For a non-decima
family, write the equivalent generator against that vendor's reference code
(see `gen_parity.py` for the Julia example). Python tooling dependencies:
`backend/src/main/python/requirements.txt`.

**Step 3 — prove numerical parity before benchmarking.** Add the
`(model folder, fixture resource)` pair to the `variants` list in
[DecimaONNXParityTest](../backend/src/test/scala/agentica/decisionModel/DecimaONNXParityTest.scala)
(one line for decima-family models) and run the suite. JVM probabilities must
match the reference within 0.02 across every kind, sum to 1, and expose
`expectedLevel` for score. A parity failure means tokenization, rendering,
or config interpretation diverges — fix that first; bake-off numbers from an
unvalidated integration are worthless. Tests cancel cleanly when artifacts
are absent, so the suite stays green on machines without the models.

**Step 4 — run the bake-off matrix**, one invocation per corpus with the
incumbent included so the comparison is paired on identical items:

```bash
mvn test-compile exec:exec -Dexec.classpathScope=test \
  -Dexec.args="-classpath %classpath agentica.decisionModel.DecisionBakeoffMain --corpus decisionModel/corpus.json <new-model-folder> decima-base-clean-int8"
```

Repeat for `decisionModel/vendor-decima-bench.json` and the generated
SO-Arena corpus. Compare against the baselines in §5, reading the caveats
first: vendor-bench contamination for non-clean decima variants, the small
hand-written Agentica corpus, exact-match vs official SO-Arena scoring, and
the 512-token truncation confound. Judge decision quality (accuracy, mean
p(gold), order flips) before latency; treat cross-run latency ratios as
indicative only (§5.4).

**Step 5 — selection is a licensing decision too.** Re-verify provenance of
the exact pinned artifact before adopting anything; the bake-off answers
"is it good", not "may we ship it".

### 9.2 Reproducing the current comparison

From `backend/`, with model folders installed under `AppDirs.modelsDir`:

```bash
mvn test
mvn test-compile exec:exec -Dexec.classpathScope=test \
  -Dexec.args="-classpath %classpath agentica.decisionModel.DecisionBakeoffMain julia-1.5-onnx decima-small-int8 decima-base-clean-int8 decima-base-int8"
mvn test-compile exec:exec -Dexec.classpathScope=test \
  -Dexec.args="-classpath %classpath agentica.decisionModel.DecisionBakeoffMain --corpus decisionModel/vendor-decima-bench.json julia-1.5-onnx decima-small-int8 decima-base-clean-int8 decima-base-int8"
```

For SO-Arena, supply `--corpus <path-to-generated-so-arena-corpus.json>`
with the same model folders. The extractor takes the pinned data archive
directory containing `inputs.jsonl` and `answers.jsonl`; the full fixture
and reports are local, not tracked. The runner writes
`decision-bakeoff/bakeoff-report-<corpus-name>.{md,json}` under
`AppDirs.dataDir`. **Each invocation overwrites that corpus's report**:
run all comparison models in one invocation, or preserve each report
before the next run. The current four-model comparison was reconstructed
from earlier two-model, base-clean, and base-only report sets; only
model-agnostic corpora and reference fixtures under `backend/src/test`
are versioned. The historical local reports are not a durable CI artifact.

### 9.3 References

Local sources:

- [API and model loader](../backend/src/main/scala/agentica/decisionModel/DecisionModel.scala),
  [decima profile](../backend/src/main/scala/agentica/decisionModel/DecimaLateInteractionProfile.scala),
  [bake-off runner](../backend/src/test/scala/agentica/decisionModel/DecisionBakeoffMain.scala).
- [Agentica corpus](../backend/src/test/resources/decisionModel/corpus.json),
  [vendor sample](../backend/src/test/resources/decisionModel/vendor-decima-bench.json),
  [SO-Arena extractor](../backend/src/main/python/onnx/extract_so_arena.py),
  [Python reference generator](../backend/src/main/python/onnx/gen_parity_decima.py).

External sources (model cards are vendor claims, not independent validation):

- [decima-small model card](https://huggingface.co/amyrmahdy/decima-small),
  [decima-base model card](https://huggingface.co/amyrmahdy/decima-base),
  [decima-base-clean model card](https://huggingface.co/amyrmahdy/decima-base-clean),
  [decima-agent model card](https://huggingface.co/amyrmahdy/decima-agent).
- [Decima repository and training implementation](https://github.com/amyrmahdy/decima),
  [mmBERT paper](https://arxiv.org/abs/2509.06888),
  [decima-guard-small model card](https://huggingface.co/amyrmahdy/decima-guard-small).
- [SO-Arena benchmark and leaderboard](https://lichenlillc.github.io/SO-Arena/),
  [evaluator and scoring rules](https://github.com/holdrain/SO-Arena/blob/main/evaluator/README.md),
  [reproduction guide](https://github.com/holdrain/SO-Arena/blob/main/docs/USAGE.md).
- [JevBench leaderboard](https://benchmarkheaven.com/jev-models),
  [methodology](https://benchmarkheaven.com/jev-models/methodology/v1.6.1),
  [SLCMB](https://supersoniclabs.ai/slcmb/).
