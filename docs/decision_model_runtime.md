# Decision Model Runtime and Evaluation

> Status: AG-63 research spike. The JVM runtime and benchmark tooling exist, but
> no decision model is wired into Agentica's production control flow. Results below
> are exploratory, not a deployment gate. The benchmark/extractor and additional
> parity fixtures are still under review in the working tree; do not assume they
> are available on the base branch.

---

## 1. Overview

Agentica is investigating a decision model — an in-process CPU runtime or a
hosted decision-model API — for bounded judgments: whether an answer passes an
evaluation, whether retrieval should continue, which corpus or next action to
choose, and whether context should be compacted. A decision model returns probabilities over caller-supplied options;
it does not generate the answer or replace the agent LLM. The intended benefit
is a local, comparatively cheap control signal, but only if its *real-task*
errors, calibration, latency, and licensing meet the needs of the particular
decision point.

**Working choice: the decision model is not adopted for eval judging (AG-64).**
Human adjudication (§5.6) shows the hosted `elephant-1` tracking document-grounded
judgment at 15/16 questions (baseline rendering, 48/50 answers), but the qwen judge
tracks it at only 8/16 because it judges against the reference alone. The actionable
gap is the eval judge's grounding, not model insertion; the backtest tooling is
retained for other decision shapes. For those shapes, local
`decima-base-clean-int8` remains the license-clean default where offline inference
is required, with the capability ceiling and truncation caveats of §5.2 and §5.9.
Keep the LLM judge and existing deterministic checks authoritative until
representative, labeled data supports a narrower handoff.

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

The public [InternalDecisionModel API](../backend/src/main/scala/agentica/decisionModel/InternalDecisionModel.scala)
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
and [LocalDecisionModelParityTest](../backend/src/test/scala/agentica/decisionModel/LocalDecisionModelParityTest.scala).

**Important behavioral difference:** the vendor's decima serving path rejects
over-budget states; our profile truncates the state and reports `truncated`.
The bake-off still scores those predictions. This is useful for exploring a
failure mode, but not vendor-serving parity for long inputs and not a safe
production policy for consequential judgments.

---

## 4. Experiments

The reusable [DecisionBakeoffMain](../backend/src/test/scala/agentica/decisionModel/DecisionBakeoffMain.scala)
runs every provider configured in `src/test/resources/decisionModel/decision-config.json` — local ONNX folders
and hosted endpoints alike, through the shared `Decider` contract — over every
configured corpus. It records
exact-match accuracy per family, mean probability of the gold option
(`mean p(gold)`), one cyclic option-rotation trial per **choice** item, model
reported state truncation, and per-request p50/p95 latency after two warmups.
Neither `noul` nor ordered `score` is rotated. This is **one** rotation, not a
comprehensive permutation reliability test; no missing-answer/null probe has
been run.

The primary results in §5 come from the companion
[DecisionJudgeBacktest](../backend/src/test/scala/agentica/decisionModel/DecisionJudgeBacktest.scala):
it builds a frozen sample of real qwen-judged eval answers, then runs six
renderings of the same score-3/binary judgment through every configured model —
local ONNX folders and hosted endpoints alike — and reports agreement, per-class
recall, calibration ordering and latency per case. The sample and renderings are
described in §5.1; the corpus benchmarks remain in §5.9.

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

The primary results are from the **judge backtest**: a frozen sample of real
eval judgments replayed through every candidate model under six renderings. The
AG-63 corpus bake-off is retained in §5.9 because §7 still cites it for decision
shapes the judge sample does not exercise (routing, retrieval stopping,
compaction, conflict detection).

### 5.1 Method: frozen sample, models and renderings

The sample is built from the last 25 qwen-judged eval runs (59 provider
sweeps): judged answers are harvested, identical (document, question, answer)
triples deduplicated, and 100 cases sampled minority-first (wrong → partial →
correct, round-robin across questions) so scarce classes are represented and
every question contributes equally. Composition: **9 wrong, 53 partial, 38
correct** across 22 questions in 2 documents; no identical answer was judged
with conflicting verdicts. The same frozen sample and case order are used for
every model and rendering; the local models are deterministic.

| Model | Engine | Context | Notes |
|---|---|---|---|
| `decima-base-clean-int8` | local ONNX | 512 state tokens | License-clean AG-63 candidate |
| `julia-1.5-onnx` | local ONNX | 1024 tokens | Marker-profile baseline |
| `elephant-1` | hosted Valar Decisions API | 16K tokens | Billed per decision; network latency |

| Rendering | Kind | What it isolates |
|---|---|---|
| `baseline` | score-3 | Judge-order triple with rubric-compressed option descriptions |
| `rubricInState` | score-3 | Whether making the judge's rules visible changes behaviour |
| `bareOptions` | score-3 | How much the option descriptions contribute |
| `answerFirst` | score-3 | Truncation position (candidate answer protected from the tail cut) |
| `binaryStrict` | noul | Fully correct vs partial-or-wrong (acceptability) |
| `binaryLenient` | noul | Fundamentally wrong vs not (pre-filter) |

Metrics: agreement with the qwen judge; **partial recall** (of qwen-partial
cases, how many the model also calls partial) and its complement **leniency**
(partial→correct), which dominate the error budget; per-class recall; mean
expected level per qwen class (calibration ordering); for binary variants,
recall of the flagged class and false alarms on the other.

### 5.2 Score-3 renderings

Cells: `agreement · partial recall · leniency · wrong recall · correct recall`.

| Rendering | decima-base-clean | elephant-1 | julia-1.5 |
|---|---|---|---|
| baseline | 40/100 · 4/53 · 47 · 4/9 · 32/38 | **57/100 · 10/53 · 42 · 9/9 · 38/38** | 31/100 · 3/53 · 39 · 5/9 · 23/38 |
| rubricInState | 36/100 · 4/53 · 42 · 5/9 · 27/38 | **68/100 · 24/53 · 28 · 9/9 · 35/38** | 33/100 · 21/53 · 7 · 6/9 · 6/38 |
| bareOptions | 39/100 · 2/53 · 51 · 2/9 · 35/38 | 50/100 · 3/53 · 48 · 9/9 · 38/38 | 46/100 · 11/53 · 42 · 0/9 · 35/38 |
| answerFirst | 39/100 · 3/53 · 46 · 5/9 · 31/38 | 56/100 · 10/53 · 43 · 9/9 · 37/38 | 31/100 · 4/53 · 40 · 4/9 · 23/38 |

1. **The hosted model is materially better.** elephant-1 reaches 57/100 at
   baseline — above both local models — with perfect wrong and correct recall
   (9/9, 38/38). Its only weak class is partial (10/53), the boundary every
   model misses.
2. **The rubric channel works only for the instruction-capable model.**
   `rubricInState` lifts elephant-1 from 57 to **68/100**, partial recall 10→24,
   leniency 42→28, while keeping correct recall at 35/38 and wrong at 9/9. For
   decima the same text changes nothing (4→4 partial recall); for julia it moves
   the operating point instead of improving discrimination (partial 21/53 but
   correct recall collapses 23→6). Adding rules helps only where the model can
   use them. Against human labels (§5.6), however, baseline beats `rubricInState`
   (48 vs 41 case-level): the rubric text converges toward qwen's over-strictness,
   not toward correctness.
3. **Local models are at a capability ceiling for this task.** Across all four
   renderings decima stays at 36–40/100 agreement and julia at 31–46/100;
   removing the option descriptions (`bareOptions`) degrades decima to 2/53
   partial recall, so the descriptions contribute but cannot carry the
   capability. This rules out both the 512-token budget and the rubric channel
   as explanations.
4. **Julia's `bareOptions` 46/100 is a leniency trap, not a win.** It calls
   35/38 correct and 0/9 wrong: the highest raw agreement among its variants,
   with no useful signal on the classes that matter.

### 5.3 Binary renderings

| Rendering | decima-base-clean | elephant-1 | julia-1.5 |
|---|---|---|---|
| binaryStrict | 60/100 · caught 34/62 deficient · 12/38 false alarms | 58/100 · caught 20/62 · **0/38 false alarms** | 58/100 · caught 29/62 · 9/38 |
| binaryLenient | 13/100 · caught 3/9 wrong · 81/91 false alarms | **97/100 · 9/9 · 3/91** | 18/100 · 8/9 · 81/91 |

- **binaryLenient is not a broken framing.** elephant-1 reaches 97/100, catches
  all nine wrong answers and falsely flags three of 91 non-wrong ones. The local
  models' collapse to "fundamentally wrong" on ~82/100 cases is an
  out-of-distribution rendering artifact, not a property of the question shape.
- **binaryStrict trades recall for precision.** elephant-1 never flags a correct
  answer (0/38) but catches only 20/62 deficient ones (9 wrongs + 11 partials).
  decima catches 34/62 at the cost of 12 false alarms. As an advisory
  "human, look here" flag, elephant's precision-first profile is preferable; as
  a gate, neither is sufficient.

### 5.4 Calibration ordering

Mean expected level by qwen class (0 = wrong … 2 = correct):

| Model | baseline | rubricInState | monotone |
|---|---|---|---|
| elephant-1 | 0.102 / 1.592 / 1.838 | 0.062 / 1.476 / 1.812 | yes, wide separation |
| julia-1.5 | 0.952 / 1.190 / 1.235 | 0.743 / 0.838 / 0.865 | yes, compressed |
| decima-base-clean | 0.953 / 1.461 / 1.366 | 0.867 / 1.250 / 1.220 | **no** (partial > correct) |

Only elephant-1's probabilities order the classes with usable separation;
decima's are not monotone, so no threshold on its expected level is meaningful.
This is ordering, not calibration: ECE/reliability against human labels is
still unmeasured (§5.8).

### 5.5 Head-to-head and residual weakness

On the 25 cases where decima and elephant-1 disagree at baseline, elephant-1
matches qwen 20 times, decima 3, neither 2. Against julia the split is 29 vs 3
(37 disagreements). The hosted model dominates pairwise, not just on aggregate.

The remaining error is concentrated and systematic: in the best variant
(elephant-1 `rubricInState`) **28 of 53 qwen-partials are still called
correct**, clustered in completeness-heavy questions — claims-process items
(4), Exhibit 10 rolling returns (4), contact methods (3), Exhibit 15 turnover
(3). These are the cases where qwen's rubric counts missing list items; even an
instruction-capable model does not fully operationalize item counting from a
paragraph of rules.

### 5.6 Human adjudication and transcription errors

A 50-case subset of the frozen sample was adjudicated by the project owner against
the source documents — not against the reference answer — with the blind-first
`verify.html` UI: the reviewer commits a verdict before seeing qwen's or any model's
output. Two cases whose answers carry correct values but a mis-transcribed chart
label (`Nov-24` instead of `Mar-24`) were corrected to `correct` after the
transcription check below. Adjusted distribution: **40 correct, 3 partial, 7 wrong**.

The labels are **not 50 independent observations**: the 50 answers cover 20 distinct
questions (one answered 5×, three 4×, five 3×, seven 2×, four once). Case-level
agreement overweights repeated questions, so the per-question view over the 16
questions with unanimous human labels is the fairer estimate.

| Rater | case-level (50 answers) | per-question (16 unanimous) |
|---|---|---|
| elephant-1 (baseline) | 48/50 | **15/16** |
| decima-base-clean | 38/50 | 12/16 |
| julia-1.5 | 33/50 | 10/16 |
| qwen judge | 26/50 | **8/16** |

Qwen's disagreement is systematic, not random: 21 of its 22 case-level errors are
"human correct → qwen partial", concentrated in three questions (claims process,
About Nifty 50, annual OPD cover). The reviewer's notes repeat the same reason: the
extra information is in the document but not in the reference answer. Qwen judges
against the reference alone, so it penalises document-grounded additions it cannot
verify; the models' apparent leniency was mostly *correct* leniency.

Against human truth the rendering conclusion also changes: **baseline beats
`rubricInState`** for elephant-1 (48 vs 41 case-level), because the rubric text
pushes the model toward qwen's over-strictness rather than toward correctness.
`binaryLenient` for elephant-1 reaches **50/50** on the labeled subset — a perfect
"fundamentally wrong" pre-filter.

**Transcription versus answering errors.** Checking the suspect cases against the
converted Markdown and the hand-verified `nifty-50-whitepaper-2024.facts.json` split
the error sources:

- **c040 / c084 (Nov-24 instead of Mar-24): VLM transcription error.** The Markdown
  contains `| Nov-24 | 2775 | 522 |`; the facts file records the last Exhibit 17
  point as **Mar-24** with index-fund AUM 522 (and 2775 as the ETF-series
  distractor). Values are right; the axis label was misread. The answering model
  faithfully quoted the Markdown.
- **c022 (11.07% universe weight): answering-model error.** The Markdown has 27.91%
  correctly in Exhibit 4's universe column; 11.07% comes from Exhibit 5 (a
  single-stock maximum and the table total). The model picked the wrong column.
- **c088 (missing footnote): VLM omission.** The Markdown lacks the Exhibit 4
  footnote on 1995 full-market-cap versus 2024 free-float weights, so the answer
  correctly reported its absence from what it was given.

Two of the three investigated failures originate in transcription, not generation.
Date/number mismatches in eval results should therefore be checked against the
Markdown before being treated as model fabrication.

**Decision: the decision model is not adopted for eval judging.** The hosted model
tracks document-grounded human judgment closely (15/16 questions), but that argues
for fixing the *judge's grounding*, not for inserting a second model into the judge
path. The backtest tooling is retained as reusable infrastructure for other decision
shapes.

### 5.7 Latency, truncation and cost

| Model | p50 | p95 | max | truncated (baseline) |
|---|---|---|---|---|
| julia-1.5 | 751 ms | 2,428 ms | 3,838 ms | 0/100 |
| decima-base-clean | 2,609 ms | 5,256 ms | 5,542 ms | 11/100 |
| elephant-1 | 12,385 ms | 30,175 ms | 35,520 ms | 0/100 |

The hosted model removes the truncation problem (16K context) but is ~5× slower
than decima and ~16× slower than julia. A full six-variant run over 100 cases is
600 billed decisions and took ~70 minutes with two workers at the default
`standard` completion window; `priority`/`asap` may trade cost for latency. This
confines the hosted model to batch/offline judging, not interactive gates.

### 5.8 Caveats

- **qwen is the reference, not ground truth.** Agreement measures tracking of
  that judge, which is itself an LLM. A 50-case subset is now human-adjudicated
  (§5.6), and it shows qwen agreeing with the human only 26/50; the remaining 50
  cases are unlabeled.
- **The sample is clustered and small.** 100 cases over 22 questions; repeated
  questions are not independent observations, and per-class counts (9 wrong) are
  thin.
- **One run per model.** Local models are deterministic; the hosted model was
  run once, so its variance is unmeasured.
- **The rendering is not the full judge prompt.** It carries the verdict
  definitions and a compressed rule set, not the item-counting/exact-value
  procedures; a fully rubric-faithful rendering may behave differently.
- **One decima case shifted after the ONNX Runtime upgrade** (partial recall
  5/53 → 4/53), consistent with numerics moving within the 0.02 parity tolerance.

### 5.9 Corpus benchmarks (AG-63 bake-off)

Retained for the decision shapes the judge sample does not exercise. Counts are
exact-match decisions from the JVM bake-off, not official vendor or SO-Arena
scores. Model IDs are `julia-1.5`, `decima-small-int8`, `decima-base-clean-int8`,
and `decima-base-int8` respectively.

#### 5.9.1 Agentica corpus (31)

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

#### 5.9.2 Decima vendor sample (75)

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

#### 5.9.3 SO-Arena subset (992)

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

#### 5.9.4 Latency and confidence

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

1. **Do not adopt the decision model for eval judging (AG-64 closed).** The
   human-adjudicated subset (§5.6) shows the hosted `elephant-1` tracking
   document-grounded judgment at 15/16 questions (baseline rendering, 48/50
   answers), while the qwen judge tracks it at 8/16 because it sees only the
   reference. That gap is a judge-grounding problem: fix the judge (document-
   grounded rubric or evidence) rather than inserting a second model into the
   path. The backtest tooling stays as reusable infrastructure for other shapes.
2. **Local models remain usable only for narrower shapes.**
   `decima-base-clean-int8` stays the license-clean local default for offline
   experiments and the `binaryStrict` advisory flag (60/100, 34/62 deficient
   caught), but the judge backtest shows a capability ceiling for score-3
   judging: no local rendering exceeds 40/100 agreement.
3. **Keep decima-small and Julia as baselines; retain decima-base as an
   ablation only.** The base family shares a scorer contract with small but not
   the same encoder or training provenance. Reconsider selection if real-data
   metrics disagree with the frozen-sample results.
4. **Treat model license and training provenance separately.** Decima artifacts
   are labeled Apache-2.0, but small/base (and base-derived agent) disclose
   non-commercial source datasets. Base-clean explicitly excludes such datasets,
   per its model card. Whether source-data restrictions attach to weights is
   legally unsettled; this is a conservative engineering choice, not legal
   advice. Verify the exact pinned artifact, upstream base license, and
   provenance before redistribution/commercial shipping.
5. **Do not silently act on truncated states.** The JVM exposes a truncation
   flag; upstream decima serving rejects such requests. The hosted model removes
   truncation (16K context, 0/100 truncated), but any local production path must
   fail, summarize/window with validation, or escalate to the LLM instead of
   trusting the cut-off prediction.
6. **No generic mmBERT-small model is available to drop in.** Training one would
   require its own data provenance, calibration, export, and independent
   parity/capability evaluation. The hosted model now covers the score-3 judge
   shape; a local model for it would need fine-tuning on judge data, not merely
   a larger context.

---

## 7. Planned Integration Scope and Fit Assessment

AG-19 defines the decision model as the memory control plane (write path, read
path) plus bounded eval judgments. The assessment below is a **pre-implementation
judgment from the evidence in §5** — the judge backtest in §5.1–5.8 and the
corpus benchmarks in §5.9 — not a test result. It deliberately narrows AG-19's
"control plane" framing to what the current evidence supports.

| Decision point | Ticket | Shape | Placement | Evidence we have | Verdict |
|---|---|---|---|---|---|
| Eval pass/fail + rubric score | AG-64 (also AG-28) | `noul`, `score` | Batch/async judge seam | Human labels: elephant-1 48/50 answers (15/16 questions) vs qwen 26/50 (8/16) (§5.6); elephant-1 `binaryLenient` 50/50 on the labeled subset | **Not adopted — fix judge grounding instead (AG-64 closed)** |
| Completion verification | AG-58 | `noul`, advisory | Turn end | elephant-1 `binaryLenient` 97/100, 9/9 wrong caught, 3/91 false alarms (§5.3) | Plausible as an advisory tier behind deterministic checks |
| Adaptive retrieval stopping | AG-65 | `noul`/`choice` | Per retrieval round | 7/10 `retrieval_stopping` | Promising, unproven — shadow before gating |
| Corpus routing | AG-65 | `choice` | Per round | Failed both routing cases (0/2); SO-Arena intent-hard 34% | **Weak/negative — needs its own corpus** |
| Chunk relevance pruning | AG-59 | per-chunk binary | Per chunk, high volume | SO-Arena retrieval 53/50/22%; no query+chunk test | **No supporting evidence — do not build the gate yet** |
| Compaction trigger + candidate choice | AG-19/57 | `score` + `choice` | Per turn | 7/11 family; 2/2 candidate/strategy choice; 4 misses | Mixed; the trigger is already mostly deterministic |
| Fact add/update/invalidate/skip | AG-19 (via AG-49) | `choice`, NLI-ish | Per extracted fact | Failed both conflict/duplicate cases (0/2) | **Negative — defer to memory phase** |
| No-actionable-delta (scheduled) | AG-61 | `noul` | Background | No direct test; binary `noul` is the best-supported shape | Blocked on AG-50; revisit with memory work |
| Skill patch accept/rollback | AG-53 | `choice` over long diffs | Offline | None; long input | Low; keep the eval-harness gate |
| Steer vs queue mid-turn message | AG-30 (not planned) | — | — | None | Not a decision-model use; the deterministic boundary suffices |

**Cross-cutting constraints that override per-decision verdicts**

1. **The 512-token budget is a local-model constraint, not a task constraint.**
   AG-59 (query + chunk), AG-64 (full eval answers), AG-49 (transcripts) and
   AG-53 (diffs) all exceed it locally; decima truncated 11/100 judge cases and
   35% of SO-Arena. The hosted elephant-1 (16K) truncates nothing, but only at
   network latency and per-call cost. A local long-input consumer still needs a
   summarize/window-with-validation path or a longer-context model.
2. **Latency placement differs by consumer.** Local models suit shadow mode,
   batch eval, and background checks; the hosted model is batch-only (~12.4 s
   p50, p95 30 s) and unsuitable for per-chunk gates (AG-59) or tight
   per-tool-call loops.
3. **Calibration ordering is measured; calibration is not.** elephant-1's
   probabilities are monotone with wide class separation (§5.4), but
   ECE/reliability against human labels must still precede any thresholded gate.
4. **Two planned shapes are untested.** Neither pairwise relevance
   (query, chunk) nor fact conflict (fact, fact) appears in the judge sample or
   the corpora; concluding fitness for AG-59/AG-49 from today's numbers would be
   extrapolation.

**Recommended sequencing.** Eval-judge grounding (document-aware rubric, its own
ticket) → AG-58 advisory completion check (hosted `binaryLenient` evidence) →
AG-65 adaptive stopping (shadow) → dedicated chunk-relevance and fact-conflict
corpora → only then AG-59 and write-path gating → memory work
(AG-49/57/50/61). AG-61 arrives with prospective memory (AG-50), not before.
Long-state/context work is needed only if a local model is required.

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
   for the proposed asynchronous vs synchronous placements. For the hosted
   model, measure network latency distribution and completion-window effects
   (`standard` vs `priority`/`asap`).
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
  `DecisionModelProfile` implementation registered in `InternalDecisionModel.load`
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

**Step 3 — prove numerical parity before benchmarking.** Add a
`DistributionModel(folder, fixture, tolerance)` entry to `distributionModels` in
[LocalDecisionModelParityTest](../backend/src/test/scala/agentica/decisionModel/LocalDecisionModelParityTest.scala)
(or an `InternalModel` entry when the fixture records internals), and run the
suite. JVM probabilities must
match the reference within 0.02 across every kind, sum to 1, and expose
`expectedLevel` for score. A parity failure means tokenization, rendering,
or config interpretation diverges — fix that first; bake-off numbers from an
unvalidated integration are worthless. Tests cancel cleanly when artifacts
are absent, so the suite stays green on machines without the models.

**Step 4 — run the bake-off matrix**: add the candidate to `providers` in
`decisionModel/decision-config.json` (created from the committed
`decisionModel/decision-config.json.example`), list the corpora you want, and run once — the
incumbent stays in the same config so every comparison is paired on
identical items:

```bash
mvn test-compile exec:exec -Dexec.classpathScope=test \
  -Dexec.args="--enable-native-access=ALL-UNNAMED -classpath %classpath agentica.decisionModel.DecisionBakeoffMain"
```

`corpora` selects the inputs: `decisionModel/corpus.json`,
`decisionModel/vendor-decima-bench.json`, `decisionModel/parity-decima.json`
(parity fixtures act as a reference-distribution benchmark with divergence
metrics), and any generated SO-Arena corpus path. Compare against the
baselines in §5.9, reading the caveats
first: vendor-bench contamination for non-clean decima variants, the small
hand-written Agentica corpus, exact-match vs official SO-Arena scoring, and
the 512-token truncation confound. Judge decision quality (accuracy, mean
p(gold), order flips) before latency; treat cross-run latency ratios as
indicative only (§5.9.4).

**Step 5 — selection is a licensing decision too.** Re-verify provenance of
the exact pinned artifact before adopting anything; the bake-off answers
"is it good", not "may we ship it".

### 9.2 Reproducing the current comparison

From `backend/`, with model folders installed under `AppDirs.modelsDir`:

```bash
mvn test
mvn test-compile exec:exec -Dexec.classpathScope=test \
  -Dexec.args="--enable-native-access=ALL-UNNAMED -classpath %classpath agentica.decisionModel.DecisionBakeoffMain"
mvn test-compile exec:exec -Dexec.classpathScope=test \
  -Dexec.args="--enable-native-access=ALL-UNNAMED -classpath %classpath agentica.decisionModel.DecisionJudgeBacktest"
```

Both tools read `decisionModel/decision-config.json` fresh from disk (a missing
file is an error, never a silent example fallback); `providers` lists local folders and hosted
endpoints, `corpora` the bake-off inputs, `variants`/`sample` the judge
backtest settings. `--dry-run` prints the rendered request payloads without
sending anything.

For SO-Arena, add the generated corpus path to `corpora`. The extractor takes
the pinned data archive directory containing `inputs.jsonl` and
`answers.jsonl`; the full fixture and reports are local, not tracked. Runs
write timestamped directories — `decision-bakeoff/<run-ts>/` and
`decision-judge/<run-ts>/` under `AppDirs.dataDir` — so earlier results are
never overwritten. Only model-agnostic corpora and reference fixtures under
`backend/src/test` are versioned; run reports stay in the data directory and
are not a durable CI artifact.

### 9.3 References

Local sources:

- [API and model loader](../backend/src/main/scala/agentica/decisionModel/InternalDecisionModel.scala),
  [decima profile](../backend/src/main/scala/agentica/decisionModel/DecimaLateInteractionProfile.scala),
  [bake-off runner](../backend/src/test/scala/agentica/decisionModel/DecisionBakeoffMain.scala),
  [judge backtest](../backend/src/test/scala/agentica/decisionModel/DecisionJudgeBacktest.scala).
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
