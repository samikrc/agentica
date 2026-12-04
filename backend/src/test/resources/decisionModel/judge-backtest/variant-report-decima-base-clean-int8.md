# Decision-judge rendering variants

Model: `decima-base-clean-int8` — frozen baseline sample, 100 cases. Same cases and same model in every variant; only the rendering changes.

Methodology and the pre-registered decision rule: see the `DecisionJudgeVariants` Scaladoc.

## Three-way (score) variants

| variant | agreement | agreement (untruncated) | **partial recall** | leniency (partial→correct) | wrong recall | truncated |
|---|---|---|---|---|---|---|
| baseline | 40/100 | 37/89 | **5/53** | 46 | 4/9 | 11 |
| rubricInState | 39/100 | 35/85 | **6/53** | 40 | 5/9 | 15 |
| bareOptions | 39/100 | 37/89 | **2/53** | 51 | 2/9 | 11 |
| answerFirst | 39/100 | 38/89 | **3/53** | 46 | 5/9 | 11 |

## Binary (noul) variants

Strict: true = fully correct, false = partial or wrong. Lenient: true = fundamentally wrong, false = partial or correct.

| variant | agreement | caught (deficient / wrong) | false alarms | truncated |
|---|---|---|---|---|
| binaryStrict | 60/100 | deficient 34/62 | 12/38 | 10 |
| binaryLenient | 13/100 | wrong 3/9 | 81/91 | 10 |

## Calibration sketch: mean expected level (0=wrong .. 2=correct) by qwen verdict

| variant | wrong | partial | correct | monotone? |
|---|---|---|---|---|
| baseline | 0.955 | 1.461 | 1.362 | NO |
| rubricInState | 0.870 | 1.247 | 1.224 | NO |
| bareOptions | 1.088 | 1.582 | 1.481 | NO |
| answerFirst | 0.866 | 1.455 | 1.369 | NO |

## Confusion matrices (rows: qwen, columns: shadow)

### baseline

| | wrong | partial | correct |
|---|---|---|---|
| **wrong** | 4 | 3 | 2 |
| **partial** | 2 | 5 | 46 |
| **correct** | 7 | 0 | 31 |

### rubricInState

| | wrong | partial | correct |
|---|---|---|---|
| **wrong** | 5 | 2 | 2 |
| **partial** | 7 | 6 | 40 |
| **correct** | 7 | 3 | 28 |

### bareOptions

| | wrong | partial | correct |
|---|---|---|---|
| **wrong** | 2 | 3 | 4 |
| **partial** | 0 | 2 | 51 |
| **correct** | 3 | 0 | 35 |

### answerFirst

| | wrong | partial | correct |
|---|---|---|---|
| **wrong** | 5 | 3 | 1 |
| **partial** | 4 | 3 | 46 |
| **correct** | 5 | 2 | 31 |

### binaryStrict

| | true | false |
|---|---|---|---|
| **true** | 26 | 12 |
| **false** | 28 | 34 |

### binaryLenient

| | true | false |
|---|---|---|---|
| **true** | 3 | 6 |
| **false** | 81 | 10 |

## Reading

The pre-registered rule: `rubricInState` materially beating `baseline` on partial recall — and keeping the gain on the untruncated subset, since the rubric adds state tokens and raises truncation — supports the rubric-channel explanation. Flat results across all variants support the capability-ceiling reading. `bareOptions` measures how much the compressed verdict definitions contributed at all; `answerFirst` measures whether truncating the candidate answer is what drives leniency.
