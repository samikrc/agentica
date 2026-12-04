# Decision-judge rendering variants

Model: `julia-1.5-onnx` — frozen baseline sample, 100 cases. Same cases and same model in every variant; only the rendering changes.

Methodology and the pre-registered decision rule: see the `DecisionJudgeVariants` Scaladoc.

## Three-way (score) variants

| variant | agreement | agreement (untruncated) | **partial recall** | leniency (partial→correct) | wrong recall | truncated |
|---|---|---|---|---|---|---|
| baseline | 31/100 | 31/100 | **3/53** | 39 | 5/9 | 0 |
| rubricInState | 33/100 | 33/100 | **21/53** | 7 | 6/9 | 0 |
| bareOptions | 46/100 | 46/100 | **11/53** | 42 | 0/9 | 0 |
| answerFirst | 31/100 | 31/100 | **4/53** | 40 | 4/9 | 0 |

## Binary (noul) variants

Strict: true = fully correct, false = partial or wrong. Lenient: true = fundamentally wrong, false = partial or correct.

| variant | agreement | caught (deficient / wrong) | false alarms | truncated |
|---|---|---|---|---|
| binaryStrict | 58/100 | deficient 29/62 | 9/38 | 0 |
| binaryLenient | 18/100 | wrong 8/9 | 81/91 | 0 |

## Calibration sketch: mean expected level (0=wrong .. 2=correct) by qwen verdict

| variant | wrong | partial | correct | monotone? |
|---|---|---|---|---|
| baseline | 0.952 | 1.190 | 1.235 | yes |
| rubricInState | 0.743 | 0.838 | 0.865 | yes |
| bareOptions | 1.508 | 1.564 | 1.700 | yes |
| answerFirst | 0.959 | 1.228 | 1.183 | NO |

## Confusion matrices (rows: qwen, columns: shadow)

### baseline

| | wrong | partial | correct |
|---|---|---|---|
| **wrong** | 5 | 0 | 4 |
| **partial** | 11 | 3 | 39 |
| **correct** | 8 | 7 | 23 |

### rubricInState

| | wrong | partial | correct |
|---|---|---|---|
| **wrong** | 6 | 3 | 0 |
| **partial** | 25 | 21 | 7 |
| **correct** | 18 | 14 | 6 |

### bareOptions

| | wrong | partial | correct |
|---|---|---|---|
| **wrong** | 0 | 3 | 6 |
| **partial** | 0 | 11 | 42 |
| **correct** | 0 | 3 | 35 |

### answerFirst

| | wrong | partial | correct |
|---|---|---|---|
| **wrong** | 4 | 1 | 4 |
| **partial** | 9 | 4 | 40 |
| **correct** | 4 | 11 | 23 |

### binaryStrict

| | true | false |
|---|---|---|---|
| **true** | 29 | 9 |
| **false** | 33 | 29 |

### binaryLenient

| | true | false |
|---|---|---|---|
| **true** | 8 | 1 |
| **false** | 81 | 10 |

## Reading

The pre-registered rule: `rubricInState` materially beating `baseline` on partial recall — and keeping the gain on the untruncated subset, since the rubric adds state tokens and raises truncation — supports the rubric-channel explanation. Flat results across all variants support the capability-ceiling reading. `bareOptions` measures how much the compressed verdict definitions contributed at all; `answerFirst` measures whether truncating the candidate answer is what drives leniency.
