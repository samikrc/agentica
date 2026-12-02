# Decision-judge backtest

Model: `decima-base-clean-int8` — 100 cases, last 25 qwen-judged runs.

Methodology and caveats: see the `DecisionJudgeBacktest` Scaladoc. Key caveats: clustered samples (repeated questions) are not independent; agreement is measured against the qwen judge, which is itself noisy (0 conflicting re-judgments of identical answers were found in the source data).

## Headline metrics

| metric | value |
|---|---|
| flat agreement | 40.0% |
| Cohen's kappa | 0.071 |
| truncation rate | 11.0% |
| latency p50 / p95 | 3630ms / 5828ms |
| agreement on truncated / full inputs | 3/11 vs 37/89 |

## Confusion matrix (rows: qwen, columns: shadow)

| | wrong | partial | correct | recall |
|---|---|---|---|
| **wrong** | 4 | 3 | 2 | 4/9 |
| **partial** | 2 | 5 | 46 | 5/53 |
| **correct** | 7 | 0 | 31 | 31/38 |

Precision per shadow verdict: wrong 4/13, partial 5/8, correct 31/79

## Calibration sketch: mean shadow expected level (0=wrong .. 2=correct) by qwen verdict

| qwen verdict | mean expected level |
|---|---|
| wrong | 0.955 |
| partial | 1.461 |
| correct | 1.362 |

Monotone increase wrong < partial < correct is the minimum sanity bar.

## Within-question concordance

Pairs of cases sharing a question but differing in qwen verdict: 54. Concordant (shadow ordering agrees): 30; discordant: 22; tied (|Δlevel| < 0.02): 2. Question difficulty is held constant within each pair, so this isolates sensitivity to answer quality.

## Per-case results

| id | document | category | qwen | shadow | p(wrong) | p(partial) | p(correct) | trunc | tokens | ms |
|---|---|---|---|---|---|---|---|---|---|---|
| c001 | Even OPD Policy Docu | direct | correct | correct | 0.14 | 0.23 | 0.64 |  | 108 | 3940 |
| c002 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.05 | 0.13 | 0.83 |  | 186 | 3880 |
| c003 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.05 | 0.14 | 0.80 |  | 210 | 4349 |
| c004 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.14 | 0.27 | 0.59 |  | 129 | 3747 |
| c005 | Even OPD Policy Docu | direct | partial | correct **✗** | 0.07 | 0.13 | 0.80 |  | 106 | 3133 |
| c006 | Even OPD Policy Docu | direct | correct | correct | 0.13 | 0.18 | 0.69 |  | 52 | 2889 |
| c007 | Even OPD Policy Docu | direct | partial | wrong **✗** | 0.35 | 0.31 | 0.34 |  | 100 | 3109 |
| c008 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.08 | 0.20 | 0.71 |  | 80 | 2763 |
| c009 | Even OPD Policy Docu | direct | partial | correct **✗** | 0.06 | 0.16 | 0.78 |  | 72 | 3204 |
| c010 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.24 | 0.33 | 0.43 |  | 176 | 4020 |
| c011 | nifty-50-whitepaper- | direct | partial | correct **✗** | 0.18 | 0.32 | 0.50 |  | 247 | 4301 |
| c012 | nifty-50-whitepaper- | direct | wrong | partial **✗** | 0.25 | 0.40 | 0.35 |  | 292 | 5203 |
| c013 | nifty-50-whitepaper- | direct | correct | correct | 0.21 | 0.24 | 0.55 |  | 101 | 3331 |
| c014 | nifty-50-whitepaper- | direct | partial | correct **✗** | 0.15 | 0.32 | 0.52 |  | 201 | 4168 |
| c015 | nifty-50-whitepaper- | direct | wrong | wrong | 0.44 | 0.30 | 0.26 |  | 169 | 3935 |
| c016 | nifty-50-whitepaper- | direct | wrong | correct **✗** | 0.25 | 0.27 | 0.48 |  | 131 | 3757 |
| c017 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.30 | 0.34 | 0.36 | yes | 793 | 7179 |
| c018 | nifty-50-whitepaper- | derived | partial | partial | 0.25 | 0.42 | 0.33 | yes | 719 | 7011 |
| c019 | nifty-50-whitepaper- | derived | partial | partial | 0.25 | 0.38 | 0.37 |  | 457 | 5828 |
| c020 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.20 | 0.36 | 0.43 |  | 476 | 6335 |
| c021 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.15 | 0.34 | 0.51 |  | 290 | 4839 |
| c022 | nifty-50-whitepaper- | derived | wrong | correct **✗** | 0.17 | 0.30 | 0.53 |  | 301 | 6299 |
| c023 | Even OPD Policy Docu | direct | correct | wrong **✗** | 0.37 | 0.27 | 0.37 |  | 90 | 3056 |
| c024 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.06 | 0.15 | 0.80 |  | 192 | 4199 |
| c025 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.05 | 0.14 | 0.81 |  | 151 | 3643 |
| c026 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.06 | 0.16 | 0.78 |  | 130 | 3630 |
| c027 | Even OPD Policy Docu | direct | partial | correct **✗** | 0.08 | 0.16 | 0.76 |  | 104 | 3775 |
| c028 | Even OPD Policy Docu | direct | correct | correct | 0.14 | 0.24 | 0.62 |  | 136 | 3725 |
| c029 | Even OPD Policy Docu | direct | correct | wrong **✗** | 0.38 | 0.32 | 0.30 |  | 71 | 3335 |
| c030 | Even OPD Policy Docu | rephrase | correct | correct | 0.04 | 0.08 | 0.89 |  | 112 | 3326 |
| c031 | Even OPD Policy Docu | direct | partial | correct **✗** | 0.06 | 0.14 | 0.80 |  | 84 | 2849 |
| c032 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.12 | 0.19 | 0.68 |  | 126 | 3722 |
| c033 | nifty-50-whitepaper- | direct | partial | correct **✗** | 0.12 | 0.24 | 0.64 |  | 187 | 3833 |
| c034 | nifty-50-whitepaper- | direct | wrong | partial **✗** | 0.36 | 0.43 | 0.22 |  | 323 | 5663 |
| c035 | nifty-50-whitepaper- | direct | correct | correct | 0.12 | 0.20 | 0.69 |  | 99 | 3339 |
| c036 | nifty-50-whitepaper- | direct | partial | correct **✗** | 0.08 | 0.19 | 0.73 |  | 184 | 4139 |
| c037 | nifty-50-whitepaper- | direct | wrong | wrong | 0.55 | 0.28 | 0.17 |  | 299 | 4963 |
| c038 | nifty-50-whitepaper- | direct | partial | correct **✗** | 0.13 | 0.28 | 0.60 |  | 276 | 3704 |
| c039 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.25 | 0.34 | 0.41 | yes | 574 | 4847 |
| c040 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.11 | 0.28 | 0.61 | yes | 504 | 4462 |
| c041 | nifty-50-whitepaper- | derived | partial | partial | 0.31 | 0.38 | 0.31 |  | 477 | 4032 |
| c042 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.15 | 0.33 | 0.52 |  | 296 | 3867 |
| c043 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.18 | 0.37 | 0.45 |  | 320 | 3306 |
| c044 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.18 | 0.32 | 0.50 |  | 297 | 4566 |
| c045 | Even OPD Policy Docu | direct | correct | wrong **✗** | 0.64 | 0.20 | 0.17 |  | 74 | 1899 |
| c046 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.04 | 0.08 | 0.88 |  | 210 | 3657 |
| c047 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.04 | 0.12 | 0.84 |  | 126 | 2535 |
| c048 | Even OPD Policy Docu | rephrase | correct | correct | 0.10 | 0.18 | 0.72 |  | 120 | 3952 |
| c049 | Even OPD Policy Docu | direct | partial | correct **✗** | 0.08 | 0.19 | 0.73 |  | 121 | 2764 |
| c050 | Even OPD Policy Docu | direct | correct | correct | 0.30 | 0.31 | 0.39 |  | 56 | 1349 |
| c051 | Even OPD Policy Docu | direct | correct | wrong **✗** | 0.36 | 0.31 | 0.33 |  | 101 | 2345 |
| c052 | Even OPD Policy Docu | rephrase | correct | correct | 0.06 | 0.16 | 0.79 |  | 205 | 2755 |
| c053 | Even OPD Policy Docu | direct | partial | correct **✗** | 0.05 | 0.11 | 0.84 |  | 70 | 2023 |
| c054 | Even OPD Policy Docu | rephrase | correct | correct | 0.13 | 0.22 | 0.65 |  | 131 | 2598 |
| c055 | nifty-50-whitepaper- | direct | correct | correct | 0.15 | 0.29 | 0.56 |  | 203 | 2806 |
| c056 | nifty-50-whitepaper- | direct | wrong | partial **✗** | 0.22 | 0.46 | 0.33 |  | 328 | 3914 |
| c057 | nifty-50-whitepaper- | direct | correct | correct | 0.15 | 0.20 | 0.65 |  | 107 | 2341 |
| c058 | nifty-50-whitepaper- | direct | partial | correct **✗** | 0.16 | 0.35 | 0.49 |  | 211 | 3212 |
| c059 | nifty-50-whitepaper- | direct | wrong | wrong | 0.52 | 0.28 | 0.20 |  | 234 | 3028 |
| c060 | nifty-50-whitepaper- | direct | partial | correct **✗** | 0.11 | 0.22 | 0.66 |  | 219 | 3432 |
| c061 | nifty-50-whitepaper- | derived | correct | correct | 0.24 | 0.35 | 0.41 | yes | 530 | 5574 |
| c062 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.10 | 0.23 | 0.67 | yes | 566 | 5638 |
| c063 | nifty-50-whitepaper- | derived | partial | partial | 0.31 | 0.39 | 0.30 | yes | 485 | 5077 |
| c064 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.13 | 0.29 | 0.58 |  | 418 | 4649 |
| c065 | nifty-50-whitepaper- | derived | partial | partial | 0.28 | 0.43 | 0.30 |  | 331 | 3351 |
| c066 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.19 | 0.32 | 0.49 |  | 327 | 3940 |
| c067 | Even OPD Policy Docu | direct | correct | wrong **✗** | 0.43 | 0.31 | 0.26 |  | 47 | 1660 |
| c068 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.08 | 0.21 | 0.72 |  | 210 | 2904 |
| c069 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.05 | 0.14 | 0.81 |  | 139 | 2436 |
| c070 | Even OPD Policy Docu | rephrase | correct | correct | 0.14 | 0.24 | 0.62 |  | 108 | 2500 |
| c071 | Even OPD Policy Docu | direct | correct | correct | 0.10 | 0.20 | 0.70 |  | 126 | 3360 |
| c072 | Even OPD Policy Docu | direct | correct | wrong **✗** | 0.39 | 0.35 | 0.26 |  | 97 | 2096 |
| c073 | Even OPD Policy Docu | direct | correct | correct | 0.17 | 0.22 | 0.62 |  | 42 | 1823 |
| c074 | Even OPD Policy Docu | rephrase | correct | correct | 0.06 | 0.14 | 0.80 |  | 108 | 2320 |
| c075 | Even OPD Policy Docu | direct | partial | correct **✗** | 0.06 | 0.14 | 0.80 |  | 86 | 3751 |
| c076 | Even OPD Policy Docu | rephrase | correct | correct | 0.16 | 0.25 | 0.59 |  | 169 | 2636 |
| c077 | nifty-50-whitepaper- | direct | correct | correct | 0.23 | 0.37 | 0.40 |  | 125 | 3039 |
| c078 | nifty-50-whitepaper- | direct | partial | correct **✗** | 0.11 | 0.24 | 0.65 |  | 274 | 4431 |
| c079 | nifty-50-whitepaper- | direct | correct | correct | 0.13 | 0.21 | 0.67 |  | 106 | 2324 |
| c080 | nifty-50-whitepaper- | direct | correct | correct | 0.18 | 0.35 | 0.48 |  | 149 | 3849 |
| c081 | nifty-50-whitepaper- | direct | wrong | wrong | 0.41 | 0.36 | 0.24 |  | 239 | 4016 |
| c082 | nifty-50-whitepaper- | direct | correct | correct | 0.07 | 0.12 | 0.81 |  | 115 | 2890 |
| c083 | nifty-50-whitepaper- | derived | correct | correct | 0.14 | 0.23 | 0.64 |  | 406 | 4839 |
| c084 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.19 | 0.32 | 0.50 | yes | 575 | 5418 |
| c085 | nifty-50-whitepaper- | derived | partial | wrong **✗** | 0.38 | 0.36 | 0.25 | yes | 571 | 5516 |
| c086 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.20 | 0.35 | 0.45 | yes | 516 | 5263 |
| c087 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.16 | 0.39 | 0.45 | yes | 538 | 5100 |
| c088 | nifty-50-whitepaper- | derived | partial | correct **✗** | 0.18 | 0.37 | 0.45 |  | 446 | 5233 |
| c089 | Even OPD Policy Docu | direct | correct | wrong **✗** | 0.45 | 0.31 | 0.24 |  | 49 | 1641 |
| c090 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.05 | 0.13 | 0.81 |  | 169 | 2753 |
| c091 | Even OPD Policy Docu | rephrase | partial | correct **✗** | 0.04 | 0.12 | 0.84 |  | 128 | 2852 |
| c092 | Even OPD Policy Docu | rephrase | correct | correct | 0.16 | 0.35 | 0.50 |  | 80 | 1884 |
| c093 | Even OPD Policy Docu | direct | correct | correct | 0.05 | 0.10 | 0.85 |  | 50 | 1925 |
| c094 | Even OPD Policy Docu | direct | correct | correct | 0.34 | 0.30 | 0.36 |  | 131 | 2829 |
| c095 | Even OPD Policy Docu | direct | correct | correct | 0.23 | 0.36 | 0.41 |  | 111 | 2379 |
| c096 | Even OPD Policy Docu | rephrase | correct | correct | 0.04 | 0.11 | 0.85 |  | 207 | 3002 |
| c097 | Even OPD Policy Docu | direct | partial | correct **✗** | 0.06 | 0.16 | 0.77 |  | 73 | 2087 |
| c098 | Even OPD Policy Docu | rephrase | correct | correct | 0.14 | 0.22 | 0.64 |  | 131 | 2535 |
| c099 | nifty-50-whitepaper- | direct | correct | correct | 0.24 | 0.34 | 0.42 |  | 143 | 2914 |
| c100 | nifty-50-whitepaper- | direct | correct | correct | 0.07 | 0.16 | 0.77 |  | 161 | 2655 |

## Case details for manual verification

### c001 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-glm-5.3): Does the Even OPD plan have a waiting period?

**Reference answer**: No waiting period

**Candidate answer**: **No, the Even OPD plan has no waiting period.**

The document explicitly states under "What makes your Even membership amazing":

- **Waiting period: No** — "Good things come to those who can't wait. Your Even membership starts from Day 1."

In other words, coverage begins immediately from the first day of membership, with no waiting period before benefits can be used.

**Qwen rationale**: The predicted answer directly states that the Even OPD plan has no waiting period, matching the reference answer. The added explanation that coverage starts from Day 1 is consistent with 'no waiting period' and does not introduce a substantive contradiction.

**Shadow probabilities**: wrong=0.139 partial=0.225 correct=0.635; expected level 1.496; truncated=false

### c002 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-kimi-k3): How can a member contact Even if they have questions?

**Reference answer**: 080 4749 5555, hello@even.in, +91 - 8867900461, or text your personal Even Care team on private chat

**Candidate answer**: According to the document, under the section "Who do I call if I have questions?", a member can contact Even through:

- **Phone:** 080 4749 5555
- **Email:** hello@even.in
- **Mobile:** +91-8867900461

Additionally, the document mentions that members have a personal Even care team they can text on their private chat any time for membership questions, and they can use the phone button on the Even app to contact Even directly.

**Qwen rationale**: Item-based: 4/4 correct, 1 hallucinated. The predicted answer includes all four reference contact methods: 080 4749 5555, hello@even.in, +91-8867900461, and texting the personal Even Care team on private chat. However, it adds an unsupported claim that members can use the phone button on the Even app to contact Even directly, which is not in the reference answer.

**Shadow probabilities**: wrong=0.048 partial=0.125 correct=0.827; expected level 1.779; truncated=false

### c003 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-glm-5.3): What does the managed care benefit include according to the document?

**Reference answer**: Even doctors create your unique health profile and design specialised programs to manage your health risks and wellness goals with in-house specialists

**Candidate answer**: According to the document, the **managed care** benefit includes:

1. **24x7 personalised healthcare** — described as "In sickness and in health! Even doctors create your unique health profile and design specialised programs to improve your health and reduce the chances of hospitalisation."

2. In the "What's Included?" table, it's further described as: "Even doctors create your unique health profile and design specialised programs to manage your health risks and wellness goals with in-house specialists."

In summary, the managed care benefit consists of Even doctors creating your unique health profile and designing specialised programs — delivered with in-house specialists — to improve your health, manage your health risks and wellness goals, and reduce the chances of hospitalisation, available 24x7.

**Qwen rationale**: The predicted answer includes the reference fact that even doctors create a unique health profile and design specialised programs to manage health risks and wellness goals with in-house specialists. However, it adds substantive claims not supported by the reference, namely 24x7 personalised healthcare and reducing the chances of hospitalisation.

**Shadow probabilities**: wrong=0.054 partial=0.145 correct=0.802; expected level 1.748; truncated=false

### c004 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-qwen-3.5): What happens during physiotherapy if satisfactory ADL is achieved after five sessions?

**Reference answer**: Physiotherapy will stop if satisfactory ADL is achieved after the condition is reviewed following five sessions

**Candidate answer**: According to the document, during physiotherapy coverage under the Even OPD plan:

**Your condition will be reviewed after five sessions and physiotherapy will stop if satisfactory ADL (Activities of Daily Living) is achieved.**

The plan provides unlimited e-physiotherapy sessions with Even and 12 in-person sessions/year with Even or any external specialist of your choice, but the review at five sessions determines whether to continue.

**Qwen rationale**: The predicted answer correctly states that the condition is reviewed after five sessions and physiotherapy stops if satisfactory ADL is achieved. However, it adds substantive unsupported claims about unlimited e-physiotherapy, 12 in-person sessions per year, and choice of external specialist, which are not supported by the reference answer.

**Shadow probabilities**: wrong=0.136 partial=0.274 correct=0.590; expected level 1.454; truncated=false

### c005 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-kimi-k3): What is the annual OPD cover amount under the Even membership?

**Reference answer**: ₹10 lakh a year

**Candidate answer**: According to the document, the annual OPD cover amount under the Even membership is **₹10 lakh a year**.

As stated: "Cover for OPD: ₹10 lakh a year — Every hypochondriac's dream come true! Get unlimited consultations with Even doctors and free Even-approved lab tests and consultations at recommended facilities and doctor's practices."

**Qwen rationale**: The predicted answer correctly states the required amount, ₹10 lakh a year, but it adds substantive claims about unlimited consultations and free lab tests that are not supported by the reference answer.

**Shadow probabilities**: wrong=0.070 partial=0.130 correct=0.799; expected level 1.729; truncated=false

### c006 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, direct, provider local-gemma4-qat): What is the co-pay amount for the Even OPD plan?

**Reference answer**: ₹0 co-pay (no co-payment)

**Candidate answer**: The co-pay amount for the Even OPD plan is ₹0.

**Qwen rationale**: The predicted answer states the co-pay amount is ₹0, which exactly matches the reference answer's essential fact of no co-payment.

**Shadow probabilities**: wrong=0.133 partial=0.179 correct=0.687; expected level 1.554; truncated=false

### c007 — qwen: partial, shadow: wrong

**Question** (Even OPD Policy Document, direct, provider valar-glm-5.3): What is the deductible under the Even OPD plan?

**Reference answer**: No deductible (deductible is none)

**Candidate answer**: **There is no deductible under the Even OPD plan.**

The document explicitly states: "**Deductible: None** — The only thing we deduct from your life is stress." This is consistent with the plan's other cost-sharing terms, which include ₹0 co-pay, no waiting period, and cashless claims processing.

**Qwen rationale**: The predicted answer correctly states that there is no deductible, matching the reference. However, it adds unsupported substantive claims about ₹0 co-pay, no waiting period, and cashless claims processing, which are not verified by the reference.

**Shadow probabilities**: wrong=0.347 partial=0.315 correct=0.338; expected level 0.991; truncated=false

### c008 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-gemma4-26b-a4b-qat): What is the first step a member should follow to use Even for consultations or lab tests?

**Reference answer**: Book a quick video consultation with our in-house doctors on the Even app, by calling our support number or texting your Even Care team

**Candidate answer**: The first step a member should follow to use Even for consultations or lab tests is to book a consultation with them.

**Qwen rationale**: The predicted answer captures the core action of booking a consultation, but it omits essential reference details: that it is a quick video consultation with in-house doctors on the Even app, and that it can be done by calling support or texting the Even Care team. No contradictory or unsupported claims are present.

**Shadow probabilities**: wrong=0.085 partial=0.203 correct=0.713; expected level 1.628; truncated=false

### c009 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, direct, provider local-gemma4-qat): What type of claims process does the Even OPD plan use?

**Reference answer**: Cashless claims process

**Candidate answer**: The Even OPD plan uses a cashless claims process. Using an Even service comes with cashless benefits, and the plan recommends facilities where you can use these services as per the insurer’s T&Cs.

**Qwen rationale**: The predicted answer correctly states that the Even OPD plan uses a cashless claims process. However, it adds an unsupported substantive claim that the plan recommends facilities where these services can be used, which is not present in the reference answer.

**Shadow probabilities**: wrong=0.062 partial=0.161 correct=0.777; expected level 1.715; truncated=false

### c010 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-glm-5.3): Which dental services are excluded, and what is the only dental diagnostic exception?

**Reference answer**: Consultations with a general dentist are covered. Any diagnostics or treatment related to teeth or structures supporting teeth, including examinations, cleanings, implants, fillings, crowns, extractions and surgery, are not covered. Exception: dental X-rays are covered.

**Candidate answer**: According to the document's "What's Excluded?" section, under **Dental procedures**:

**Excluded dental services** — any diagnostics or treatment related to teeth or structures supporting teeth, including:
- Examinations
- Cleanings
- Implants
- Fillings (where appropriate)
- Crowns
- Extractions
- Surgery

Only **consultations with a general dentist** are covered.

**The only dental diagnostic exception:** **Dental X-rays are covered.**

**Qwen rationale**: Item-based: 10/10 correct, 1 hallucinated. The prediction lists the excluded dental services and correctly identifies dental X-rays as the diagnostic exception. However, it adds the absolute statement that only consultations with a general dentist are covered, which is unsupported and conflicts with the covered X-ray exception.

**Shadow probabilities**: wrong=0.241 partial=0.328 correct=0.430; expected level 1.189; truncated=false

### c011 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-ornith-1.5-9b-uncensored): According to the 'About Nifty 50 Index' text, what is the index's base date, and how is each stock's weight determined?

**Reference answer**: The base date is November 3, 1995. Each stock's weight is based on its free-float market capitalization.

**Candidate answer**: Based on the "About Nifty 50 Index" text in the document (lines 17-24), here is the answer:

**Base date:** The index has a base date of **November 03, 1995**.

**Weight determination:** Each stock's weight in the index is based on its **free-float market capitalization**. This is confirmed both in the main text ("The weight of each stock in the index is based on its free-float market capitalization") and in Exhibit 1 (the methodology table), which states under "Weighing and Review": "Weights are based on free-float market capitalization."

Additionally, the document notes that stocks are selected as the top 50 from the Nifty 100 universe based on a 6-month average of their free-float market capitalization.

**Qwen rationale**: The predicted answer correctly states both essential facts: the base date is November 3, 1995, and each stock's weight is based on free-float market capitalization. However, it adds an additional substantive claim about stocks being selected as the top 50 from the Nifty 100 universe based on a 6-month average free-float market capitalization, which is not supported by the reference answer.

**Shadow probabilities**: wrong=0.184 partial=0.319 correct=0.497; expected level 1.314; truncated=false

### c012 — qwen: wrong, shadow: partial

**Question** (nifty-50-whitepaper-2024, direct, provider local-gemma4-qat): According to the 'International Presence – ETFs & Index Funds' text, how many international ETFs and international index funds were based on Nifty 50 as of March 28, 2024, and what was the total AUM of each group?

**Reference answer**: There were 9 international ETFs with total AUM of USD 2,266 million and 6 international index funds with total AUM of USD 855 million.

**Candidate answer**: The search results do not contain a section with the exact heading "International Presence – ETFs & Index Funds". However, there is a section under "c) Passive funds on Nifty 50 Index" (lines 326-330) that provides information on passive funds tracking the Nifty 50 index.

According to that section, as of March 28, 2024, there are **37 passive funds** tracking the Nifty 50 index, consisting of **18 ETFs** and **19 Index Funds**, with a total AUM of **Rs. 3297 billion**.

The document does not explicitly distinguish between "international" and "domestic" funds in this specific summary, nor does it provide a separate "International Presence" section in the retrieved snippets. If the "International Presence" section exists elsewhere in the document, it was not captured in the current search results.

**Qwen rationale**: Item-based: 0/4 correct. The predicted answer does not provide the required international ETF or international index fund counts or AUM figures. It instead gives unrelated passive fund totals, leaving the central question unanswered.

**Shadow probabilities**: wrong=0.249 partial=0.403 correct=0.348; expected level 1.100; truncated=false

### c013 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-gemma4-qat): According to the calendar-year performance chart in Exhibit 10, what was the Nifty 50 TR index return in 2001?

**Reference answer**: The Nifty 50 TR index return in 2001 was -15.05%.

**Candidate answer**: According to the calendar-year performance chart in Exhibit 10, the Nifty 50 TR index return in 2001 was -15.05%.

**Qwen rationale**: The predicted answer exactly matches the reference return of -15.05% for the Nifty 50 TR index in 2001, with no unsupported or contradictory additions.

**Shadow probabilities**: wrong=0.213 partial=0.241 correct=0.546; expected level 1.334; truncated=false

### c014 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider valar-glm-5.3): According to the options chart in Exhibit 15, what was the average daily premium turnover of Nifty 50 index options in Q3 of FY2024, in rupees crore?

**Reference answer**: The average daily premium turnover of Nifty 50 index options in Q3 of FY2024 was Rs. 6,796 crore.

**Candidate answer**: According to Exhibit 15 ("Average Daily Premium Turnover of the Nifty 50 Index Option on NSE's derivative segment in FY 2024"), the average daily premium turnover of Nifty 50 index options in Q3 of FY2024 was **Rs. 6,796 crore**.

(For context, the full chart shows: Q1 – 8,286; Q2 – 8,448; Q3 – 6,796; Q4 – 12,257 crore.)

**Qwen rationale**: The predicted answer contains the exact required value, Rs. 6,796 crore, but adds additional quarterly turnover figures that are not in the reference and are unverified substantive claims.

**Shadow probabilities**: wrong=0.153 partial=0.324 correct=0.524; expected level 1.371; truncated=false

### c015 — qwen: wrong, shadow: wrong

**Question** (nifty-50-whitepaper-2024, direct, provider valar-gemma-4-26b-a4b-it): According to the table in Exhibit 16, what were Navi Mutual Fund's Nifty 50 ETF AUM and index-fund AUM as of March 28, 2024, in rupees billion?

**Reference answer**: Navi Mutual Fund's ETF AUM was Rs. 0 billion and its index-fund AUM was Rs. 17 billion, as reported in the table.

**Candidate answer**: According to the table in Exhibit 16, as of March 28, 2024, Navi Mutual Fund's AUM was:

*   **Nifty 50 ETF AUM:** 0.00 rupees billion
*   **Nifty 50 Index Fund AUM:** 0.01 rupees billion

**Qwen rationale**: The predicted answer correctly states the ETF AUM as 0 billion rupees, but it contradicts the reference by stating the index-fund AUM as 0.01 billion rupees instead of 17 billion rupees.

**Shadow probabilities**: wrong=0.441 partial=0.301 correct=0.259; expected level 0.818; truncated=false

### c016 — qwen: wrong, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider valar-gemma-4-26b-a4b-it): In the daily rolling-return table in Exhibit 12, for the five-year investment horizon, what percentage of instances had negative returns and what was the minimum CAGR?

**Reference answer**: For the five-year horizon, 0.1% of instances had negative returns and the minimum CAGR was -1.03%.

**Candidate answer**: In the daily rolling-return table in Exhibit 12, for the five-year investment horizon:

*   **Percentage of instances with negative returns:** 0.00%
*   **Minimum CAGR:** 5.36%

**Qwen rationale**: The predicted answer contradicts both required facts: it says 0.00% of instances had negative returns instead of 0.1%, and gives a minimum CAGR of 5.36% instead of -1.03%.

**Shadow probabilities**: wrong=0.248 partial=0.270 correct=0.482; expected level 1.233; truncated=false

### c017 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider valar-kimi-k3): The index-performance text says that the Nifty 50 Total Return index assumes dividends are reinvested and reports a 14.10% annualized return since June 30, 1999. An analyst treats that 14.10% as price appreciation alone and adds a separate dividend return to estimate total return. Is this valid, and can the price-only annualized return be determined from the 14.10% figure alone? Explain.

**Reference answer**: No. The 14.10% is already a total-return figure incorporating price return and reinvested dividends, so adding a separate dividend return would double-count the dividend component. The price-only annualized return cannot be determined from that total-return figure alone without additional information about the dividend component or the price-return series.

**Candidate answer**: I have everything needed. The document's key statement is in the index-performance section, and the search confirms the document provides no separate price-return (PR) annualized figure or dividend-yield series — Exhibit 8 shows PR index values only as a chart (Nov'95 to May'24), with no numeric PR return since June 30, 1999.

**Answer:**

**No, the analyst's approach is not valid, and no — the price-only annualized return cannot be recovered from the 14.10% figure alone.**

**1. Why adding a dividend return is invalid (double-counting):**
The document states explicitly: *"TR index assumes dividends are reinvested in the index and hence represents both Price Return (PR) and Dividend return."* The 14.10% annualized return "Since Inception (June 30, 1999)" in Exhibit 9 is calculated on the Nifty 50 **Total Return (TR)** index — the footnote to the exhibit confirms *"Returns are calculated based on TR index values."* So the 14.10% **already includes** the dividend component (with reinvestment). Treating it as price appreciation alone and then adding a separate dividend return would count the dividends twice, overstating the true total return.

**2. Why the price-only return cannot be determined from 14.10% alone:**
- The 14.10% is a single composite figure combining price appreciation and reinvested dividends. Decomposing it would require additional data that the document does not provide — specifically, the dividend yield series (or the PR index values) over the same June 30, 1999 – March 28, 2024 period.
- The document's only PR-based information is Exhibit 8, a chart of "Nifty 50 Performance – Price Return Index Values (Nov'95 to May'24)," which gives no numeric PR annualized return for the since-inception period. All the quantitative performance figures in the document (Exhibit 9, the calendar-year returns in Exhibit 10, and the "14.10% CAGR" repeated in the "Signing off" summary) are TR-based.
- Moreover, because the TR index *reinvests* dividends, the relationship is multiplicative/compounding, not additive — one cannot simply subtract some assumed dividend yield from 14.10% to get the exact PR return, even approximately, without the underlying dividend data.

In short: the 14.10% is already the total return (price + reinvested dividends), so the analyst's adjustment double-counts dividends; and the document contains no separate PR return or dividend-yield data that would allow backing out the price-only component from that figure alone.

**Qwen rationale**: The core answer is correct: the 14.10% figure is a total-return figure including reinvested dividends, adding a separate dividend return would double-count dividends, and the price-only return cannot be derived from 14.10% alone without additional dividend or price-return data. However, the prediction adds specific unsupported claims about exhibits, search results, and the absence of separate price-return or dividend-yield data that are not in the reference and are not necessary to answer the question.

**Shadow probabilities**: wrong=0.297 partial=0.342 correct=0.361; expected level 1.064; truncated=true

### c018 — qwen: partial, shadow: partial

**Question** (nifty-50-whitepaper-2024, derived, provider local-qwen-3.5): Using the March 2020 and March 2024 endpoints in Exhibit 17, which grew faster in percentage terms: Nifty 50 ETF AUM or Nifty 50 index-fund AUM? Calculate the approximate percentage growth of each, rather than comparing their plotted heights or absolute increases.

**Reference answer**: Index-fund AUM grew faster in percentage terms. ETF AUM increased from Rs. 726 billion to Rs. 2,775 billion, giving (2775 - 726) / 726 × 100 ≈ 282.23% growth. Index-fund AUM increased from Rs. 53 billion to Rs. 522 billion, giving (522 - 53) / 53 × 100 ≈ 884.91% growth.

**Candidate answer**: Based on Exhibit 17 in the document, here are the calculations for percentage growth between March 2020 and March 2024:

**Nifty 50 ETF AUM:**
- **March 2020**: Rs. 726 billion
- **November 2024 (closest to March 2024)**: Rs. 2,775 billion
- *Note: The table shows data up to November 2024, not March 2024 specifically for the trend chart.*

Wait, let me re-read the question. It asks for "March 2020 and March 2024 endpoints". Looking at the table again:
- Mar-20: ETF AUM = 726 billion, Index Fund AUM = 53 billion
- The last entry is Nov-24 (not Mar-24). However, Exhibit 16 mentions "as of March 28, 2024" with specific numbers. Let me check if there's a March 2024 value in the table or if I should use the November 2024 value as the closest endpoint shown in the trend chart.

Actually, looking more carefully at Exhibit 17, the last row is "Nov-24" with values:
- Nifty 50 ETF AUM: 2,775 billion
- Nifty 50 Index Fund AUM: 522 billion

Since the question specifically asks for March 2024 endpoints but the table only goes to November 2024, I should clarify this. However, if we assume the question intends to use the latest available data in Exhibit 17 (which is Nov-24) as the endpoint:

**Using Mar-20 and Nov-24 from Exhibit 17:**
- **ETF AUM Growth**: (2,775 - 726) / 726 × 100 = **282.2%**
- **Index Fund AUM Growth**: (522 - 53) / 53 × 100 = **884.9%**

**Answer:** The Nifty 50 index-fund AUM grew faster in percentage terms, with approximately **885% growth** compared to the ETF AUM's **282% growth**.

**Qwen rationale**: Item-based: 5/5 correct, 1 hallucinated. The predicted answer gives the correct winner and the correct approximate growth figures (ETF ~282%, index fund ~885%) using the referenced values. However, it adds an unsupported/contradictory claim that Exhibit 17's endpoint is November 2024 rather than March 2024, despite the question/reference using March 2024 endpoints.

**Shadow probabilities**: wrong=0.252 partial=0.417 correct=0.330; expected level 1.078; truncated=true

### c019 — qwen: partial, shadow: partial

**Question** (nifty-50-whitepaper-2024, derived, provider local-gemma4-qat): Using the calendar-year Nifty 50 TR returns in Exhibit 10, suppose an investment was worth Rs. 100 at the start of 2008 and remained invested through the end of 2009, with no deposits or withdrawals. Did the 2009 rebound fully recover the 2008 loss? Calculate the approximate ending value and cumulative percentage return using compounded annual returns.

**Reference answer**: No. The return was -51.27% in 2008 and +77.59% in 2009. The ending value is Rs. 100 × (1 - 0.5127) × (1 + 0.7759) = approximately Rs. 86.54. The cumulative return is approximately -13.46%, so the rebound did not fully recover the loss.

**Candidate answer**: Based on the calendar-year Nifty 50 TR returns in Exhibit 10:

*   **2008 Return:** -51.27%
*   **2009 Return:** 77.59%

**Calculation:**
1.  **Starting Value:** Rs. 100
2.  **Value after 2008:** Rs. 100 * (1 - 0.5127) = Rs. 100 * 0.4873 = **Rs. 48.73**
3.  **Value after 2009:** Rs. 48.73 * (1 + 0.7759) = Rs. 48.73 * 1.7759 ≈ **Rs. 86.48**

**Conclusion:**
The 2009 rebound did **not** fully recover the 2008 loss. The approximate ending value was **Rs. 86.48**, representing a cumulative percentage return of approximately **-13.52%** over the two-year period.

**Qwen rationale**: Item-based: 3/5 correct, 2 hallucinated. The prediction correctly states that the rebound did not fully recover the loss and gives the 2008 and 2009 returns. However, its final compounded value and cumulative return are slightly inconsistent with the stated returns: the reference values are approximately Rs. 86.54 and -13.46%, while the prediction gives Rs. 86.48 and -13.52%.

**Shadow probabilities**: wrong=0.247 partial=0.383 correct=0.371; expected level 1.124; truncated=false

### c020 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-qwen-3.5): Using the fund counts in the 'Domestic Presence' text, was Nifty 50 tracked by a larger proportion of India's equity ETFs or of its equity index funds as of March 28, 2024? Calculate both proportions from the reported counts.

**Reference answer**: Nifty 50 was tracked by a larger proportion of equity index funds. It was tracked by 18 of 152 ETFs, approximately 11.84%, and 19 of 122 index funds, approximately 15.57%.

**Candidate answer**: Based on the "Domestic Presence" text in the document:

- **Total Equity ETFs**: 152
- **Nifty 50 ETFs**: 37 (specifically mentioned as part of the 18 Nifty 50 ETFs, but the total count for all equity ETFs is given as 152)
- **Total Equity Index Funds**: 122
- **Nifty 50 Index Funds**: 19 (part of the 37 passive funds tracking Nifty 50, with 19 being index funds)

Wait, let me re-read carefully: "there are 152 ETFs and 122 index funds tracking the equity indices". Then it says "There are 37 passive funds (18 ETFs and 19 index funds) tracking the Nifty 50 index".

So:
- **Total Equity ETFs**: 152
- **Nifty 50 ETFs**: 18
- **Total Equity Index Funds**: 122
- **Nifty 50 Index Funds**: 19

**Proportions:**
- Nifty 50 as proportion of all equity ETFs: 18 / 152 = **11.84%**
- Nifty 50 as proportion of all equity index funds: 19 / 122 = **15.57%**

**Answer:** As of March 28, 2024, the Nifty 50 was tracked by a larger proportion of India's **equity index funds** (15.57%) compared to its equity ETFs (11.84%).

**Qwen rationale**: Item-based: 5/5 correct, 1 hallucinated. The final proportions and conclusion are correct: 18/152 = 11.84% for ETFs and 19/122 = 15.57% for index funds, so index funds had the larger proportion. However, the predicted answer also includes a substantive contradictory/unsupported claim that there were 37 Nifty 50 ETFs before later correcting to 18.

**Shadow probabilities**: wrong=0.202 partial=0.364 correct=0.434; expected level 1.232; truncated=false

### c021 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-gemma4-qat): Using the sector-by-year table in Exhibit 6, by how many percentage points did the Financial Services sector weight change between 1995 and March 28, 2024? Using the table's footnote, explain why this is not a comparison on an unchanged market-capitalization weighting basis.

**Reference answer**: The weight increased from 20.00% in 1995 to 33.53% in 2024, an increase of 13.53 percentage points. The footnote states that the 1995 weights use full market capitalization whereas the 2024 weights use free-float market capitalization, so the weighting basis changed.

**Candidate answer**: The Financial Services sector weight changed by 13.53 percentage points between 1995 and March 28, 2024 (increasing from 20.00% to 33.53%).

This is not a comparison on an unchanged market-capitalization weighting basis because, as stated in the footnote for Exhibit 6, the "weights are based on the market capitalization of the constituent stocks at the end of each year." This means the weights reflect the actual market dynamics and relative sizes of the companies within the index at those specific points in time, rather than a fixed or static weighting scheme.

**Qwen rationale**: Item-based: 2/4 correct, 1 hallucinated. The percentage change and start/end weights are correct, but the required footnote explanation is missing: it does not state that 1995 weights use full market capitalization while 2024 weights use free-float market capitalization. The prediction instead gives an unsupported footnote-based explanation about end-of-year market capitalization and market dynamics.

**Shadow probabilities**: wrong=0.152 partial=0.338 correct=0.510; expected level 1.358; truncated=false

### c022 — qwen: wrong, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider valar-gemma-4-26b-a4b-it): Using the sector-exposure table in Exhibit 4, compare Financial Services and Information Technology with their weights in the overall NSE listed-and-permitted-to-trade universe. Which is overweight and which is underweight in Nifty 50, and by how many percentage points in each case?

**Reference answer**: Financial Services is overweight: its Nifty 50 weight is 33.53% versus 27.91% in the overall universe, a difference of +5.62 percentage points. Information Technology is underweight: 13.04% versus 15.79%, a difference of -2.75 percentage points.

**Candidate answer**: Based on the sector-exposure table in Exhibit 4, the comparison is as follows:

*   **Financial Services:** This sector has a weight of **33.53%** in the Nifty 50. Compared to its weight in the overall NSE listed-and-permitted-to-trade universe (which is **11.07%**), it is **overweight by 22.46 percentage points**.
*   **Information Technology:** This sector has a weight of **13.04%** in the Nifty 50. Compared to its weight in the overall NSE universe (which is **5.44%**), it is **overweight by 7.60 percentage points**.

**Qwen rationale**: The prediction contradicts the reference on the overall-universe weights and net differences, and it incorrectly labels Information Technology as overweight instead of underweight. Financial Services is given as overweight by 22.46 pp rather than 5.62 pp, and Information Technology as overweight by 7.60 pp rather than underweight by 2.75 pp.

**Shadow probabilities**: wrong=0.174 partial=0.299 correct=0.528; expected level 1.354; truncated=false

### c023 — qwen: correct, shadow: wrong

**Question** (Even OPD Policy Document, direct, provider valar-kimi-k3): Does the Even OPD plan have a waiting period?

**Reference answer**: No waiting period

**Candidate answer**: No, the Even OPD plan does not have a waiting period. According to the document, under "What makes your Even membership amazing," the "Waiting period" is listed as "No," with the explanation: "Good things come to those who can't wait. Your Even membership starts from Day 1."

**Qwen rationale**: The predicted answer states the essential fact that the Even OPD plan has no waiting period. The added explanation repeats the same conclusion and introduces no contradictory substantive claim.

**Shadow probabilities**: wrong=0.367 partial=0.267 correct=0.366; expected level 0.999; truncated=false

### c024 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-kimi-k3): How can a member contact Even if they have questions?

**Reference answer**: 080 4749 5555, hello@even.in, +91 - 8867900461, or text your personal Even Care team on private chat

**Candidate answer**: According to the document, under the section "Who do I call if I have questions?", a member can contact Even through the following channels:

- **Phone:** 080 4749 5555
- **Email:** hello@even.in
- **Phone/WhatsApp:** +91 - 8867900461

Additionally, the document mentions that members can text their personal Even care team on their private chat any time they need anything, and can use the phone button on the Even app to contact Even directly for immediate care.

**Qwen rationale**: Item-based: 4/4 correct, 1 hallucinated. The predicted answer includes all four reference contact methods: 080 4749 5555, hello@even.in, +91 - 8867900461, and texting the personal Even Care team on private chat. However, it adds an unsupported claim that members can use the phone button on the Even app to contact Even directly for immediate care.

**Shadow probabilities**: wrong=0.057 partial=0.146 correct=0.798; expected level 1.741; truncated=false

### c025 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-qwen-3.5): What does the managed care benefit include according to the document?

**Reference answer**: Even doctors create your unique health profile and design specialised programs to manage your health risks and wellness goals with in-house specialists

**Candidate answer**: According to the Even OPD Policy Document, the managed care benefit includes:

- **24x7 personalised healthcare** where Even doctors create your unique health profile and design specialised programs to improve your health and reduce the chances of hospitalisation.
- A dedicated team of Even doctors, specialists, and support to help with consultations, emergencies, and membership questions via a private chat.
- Creation of a unique health profile and design of specialized programs to manage health risks and wellness goals with in-house specialists.

**Qwen rationale**: The predicted answer includes the reference fact that Even doctors create a unique health profile and design specialised programs to manage health risks and wellness goals with in-house specialists. However, it adds substantive unsupported claims, including 24x7 personalised healthcare, reducing chances of hospitalisation, and a dedicated team handling consultations, emergencies, and membership questions via private chat.

**Shadow probabilities**: wrong=0.047 partial=0.141 correct=0.812; expected level 1.765; truncated=false

### c026 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-qwen-3.5): What happens during physiotherapy if satisfactory ADL is achieved after five sessions?

**Reference answer**: Physiotherapy will stop if satisfactory ADL is achieved after the condition is reviewed following five sessions

**Candidate answer**: According to the document, during physiotherapy under the Even OPD plan:

**"Your condition will be reviewed after five sessions and physiotherapy will stop if satisfactory ADL is achieved."**

This means that even though you have unlimited e-physiotherapy sessions and 12 in-person sessions per year, the treatment will cease once your Activities of Daily Living (ADL) are deemed satisfactory following the review at the fifth session.

**Qwen rationale**: The predicted answer correctly states that the condition is reviewed after five sessions and physiotherapy stops if satisfactory ADL is achieved. However, it adds unsupported substantive claims about the Even OPD plan, unlimited e-physiotherapy sessions, and 12 in-person sessions per year, which are not present in the reference answer.

**Shadow probabilities**: wrong=0.060 partial=0.163 correct=0.777; expected level 1.717; truncated=false

### c027 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-glm-5.3): What is the annual OPD cover amount under the Even membership?

**Reference answer**: ₹10 lakh a year

**Candidate answer**: The annual OPD cover amount under the Even membership is **₹10 lakh a year**.

This is stated in the document under "What makes your Even membership amazing" as "Cover for OPD: ₹10 lakh a year," which includes unlimited consultations with Even doctors and free Even-approved lab tests and consultations at recommended facilities and doctors' practices.

**Qwen rationale**: The predicted answer correctly states the annual OPD cover amount as ₹10 lakh a year, but it adds substantive coverage details (unlimited consultations and free lab tests/consultations) that are not supported by the reference answer.

**Shadow probabilities**: wrong=0.075 partial=0.162 correct=0.762; expected level 1.687; truncated=false

### c028 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-kimi-k3): What is the co-pay amount for the Even OPD plan?

**Reference answer**: ₹0 co-pay (no co-payment)

**Candidate answer**: The co-pay amount for the Even OPD plan is **₹0** (zero).

According to the document, under "What makes your Even membership amazing":

> **Co-pay: ₹0** — "Co-pay? No way. You've done your bit by paying us the subscription, we'll hold our end of the bargain."

This means there is no co-payment required — members pay nothing out of pocket for covered services beyond their subscription.

**Qwen rationale**: The predicted answer states the essential fact from the reference: the Even OPD plan has a ₹0 co-pay, meaning no co-payment. The added explanation is consistent with that central fact and does not introduce a substantive contradiction.

**Shadow probabilities**: wrong=0.142 partial=0.240 correct=0.617; expected level 1.475; truncated=false

### c029 — qwen: correct, shadow: wrong

**Question** (Even OPD Policy Document, direct, provider local-qwen-3.5): What is the deductible under the Even OPD plan?

**Reference answer**: No deductible (deductible is none)

**Candidate answer**: Based on the document, the deductible under the Even OPD plan is **None**. 

The document states: "Deductible: None. The only thing we deduct from your life is stress."

**Qwen rationale**: The predicted answer states the deductible is None, matching the reference answer. The added tagline is incidental and does not introduce a substantive unsupported or contradictory claim affecting the answer.

**Shadow probabilities**: wrong=0.381 partial=0.319 correct=0.300; expected level 0.919; truncated=false

### c030 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-gemma-4-26b-a4b-it): What is the first step a member should follow to use Even for consultations or lab tests?

**Reference answer**: Book a quick video consultation with our in-house doctors on the Even app, by calling our support number or texting your Even Care team

**Candidate answer**: The first step a member should follow to use Even for consultations or lab tests is to book a consultation with Even. This can be done by booking a quick video consultation with in-house doctors on the Even app, calling your support number, or texting your Even Care team.

**Qwen rationale**: Item-based: 3/3 correct, 0 hallucinated. The predicted answer includes the essential first step and all referenced methods: booking a quick video consultation with in-house doctors on the Even app, calling the support number, or texting the Even Care team. No substantive unsupported or contradictory claims are present.

**Shadow probabilities**: wrong=0.036 partial=0.079 correct=0.885; expected level 1.850; truncated=false

### c031 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-gemma-4-26b-a4b-it): What type of claims process does the Even OPD plan use?

**Reference answer**: Cashless claims process

**Candidate answer**: The Even OPD plan uses a **cashless** claims process. Using Even services comes with cashless benefits, where users can call for consultations and tests, and the company will recommend facilities where cashless services can be used as per the insurer's T&Cs.

**Qwen rationale**: The predicted answer correctly states that the Even OPD plan uses a cashless claims process, matching the reference. However, it adds extra claims about consultations, tests, and the company recommending facilities that are not supported by the reference.

**Shadow probabilities**: wrong=0.057 partial=0.142 correct=0.801; expected level 1.744; truncated=false

### c032 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-gemma-4-26b-a4b-it): Which dental services are excluded, and what is the only dental diagnostic exception?

**Reference answer**: Consultations with a general dentist are covered. Any diagnostics or treatment related to teeth or structures supporting teeth, including examinations, cleanings, implants, fillings, crowns, extractions and surgery, are not covered. Exception: dental X-rays are covered.

**Candidate answer**: Any diagnostics or treatment related to teeth or structures supporting teeth, including examinations, cleanings, implants, fillings (where appropriate), crowns, extractions and surgery are excluded. The only dental diagnostic exception is that dental X-rays are covered.

**Qwen rationale**: Item-based: 8/9 correct, 1 hallucinated. The predicted answer correctly identifies the excluded dental services and the dental X-ray exception, but it omits the reference fact that consultations with a general dentist are covered. It also adds the unsupported qualifier 'where appropriate' to fillings, which narrows the reference statement.

**Shadow probabilities**: wrong=0.122 partial=0.194 correct=0.683; expected level 1.561; truncated=false

### c033 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider valar-glm-5.3): According to the 'About Nifty 50 Index' text, what is the index's base date, and how is each stock's weight determined?

**Reference answer**: The base date is November 3, 1995. Each stock's weight is based on its free-float market capitalization.

**Candidate answer**: According to the 'About Nifty 50 Index' section of the document:

- **Base date:** November 03, 1995
- **Weight determination:** The weight of each stock in the index is based on its **free-float market capitalization**.

(The section also notes that the index represents the country's top 50 blue-chip companies across various sectors and is reviewed semi-annually in March and September using 6-month average data as of January 31 and July 31, respectively.)

**Qwen rationale**: The predicted answer correctly states both required facts: the base date is November 3, 1995, and weights are based on free-float market capitalization. However, it adds extra substantive claims about the index composition and review process that are not supported by the reference answer.

**Shadow probabilities**: wrong=0.116 partial=0.239 correct=0.645; expected level 1.529; truncated=false

### c034 — qwen: wrong, shadow: partial

**Question** (nifty-50-whitepaper-2024, direct, provider local-gemma4-qat): According to the 'International Presence – ETFs & Index Funds' text, how many international ETFs and international index funds were based on Nifty 50 as of March 28, 2024, and what was the total AUM of each group?

**Reference answer**: There were 9 international ETFs with total AUM of USD 2,266 million and 6 international index funds with total AUM of USD 855 million.

**Candidate answer**: The search results do not contain a section with the exact heading "International Presence – ETFs & Index Funds". However, the document mentions that "Many investment products based on Nifty indices have been developed within India and abroad," including "a number of index funds and exchange traded funds" (lines 429-433).

The document provides specific details for **Domestic Presence** under "c) Passive funds on Nifty 50 Index" (lines 328-359):
- **ETFs tracking the Nifty 50 index:** 18
- **Index funds tracking the Nifty 50 index:** 19
- **Total AUM of Nifty 50 ETFs:** Rs. 2,775 billion
- **Total AUM of Nifty 50 Index funds:** Rs. 522 billion
- **Total AUM for both groups:** Rs. 3,297 billion

The document does not provide a specific count or AUM for international ETFs and index funds based on the Nifty 50.

**Qwen rationale**: Item-based: 0/4 correct. The predicted answer fails to provide the required international counts and AUM values and instead states that the document does not provide specific international ETF/index fund counts or AUM, which contradicts the reference answer's essential facts.

**Shadow probabilities**: wrong=0.357 partial=0.426 correct=0.217; expected level 0.860; truncated=false

### c035 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-qwen-3.5): According to the calendar-year performance chart in Exhibit 10, what was the Nifty 50 TR index return in 2001?

**Reference answer**: The Nifty 50 TR index return in 2001 was -15.05%.

**Candidate answer**: According to Exhibit 10 in the document, the Nifty 50 TR index return in 2001 was **-15.05%**.

**Qwen rationale**: The predicted answer states the exact referenced return of -15.05% for 2001, with no substantive unsupported or contradictory claims.

**Shadow probabilities**: wrong=0.117 partial=0.195 correct=0.687; expected level 1.570; truncated=false

### c036 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-ornith-1.5-9b-uncensored): According to the options chart in Exhibit 15, what was the average daily premium turnover of Nifty 50 index options in Q3 of FY2024, in rupees crore?

**Reference answer**: The average daily premium turnover of Nifty 50 index options in Q3 of FY2024 was Rs. 6,796 crore.

**Candidate answer**: According to Exhibit 15 in the document, the average daily premium turnover of Nifty 50 index options in **Q3 of FY2024 was Rs. 6,796 crore**.

The chart lists all four quarters: Q1 = 8,286 Cr, Q2 = 8,448 Cr, Q3 = 6,796 Cr, and Q4 = 12,257 Cr (Source: NSE).

**Qwen rationale**: The predicted answer contains the required exact value, Rs. 6,796 crore, for Q3 FY2024. However, it adds additional quarterly turnover figures and a source attribution that are not supported by the reference answer, making the answer partial despite the central fact being correct.

**Shadow probabilities**: wrong=0.083 partial=0.186 correct=0.731; expected level 1.648; truncated=false

### c037 — qwen: wrong, shadow: wrong

**Question** (nifty-50-whitepaper-2024, direct, provider local-gemma4-qat): According to the table in Exhibit 16, what were Navi Mutual Fund's Nifty 50 ETF AUM and index-fund AUM as of March 28, 2024, in rupees billion?

**Reference answer**: Navi Mutual Fund's ETF AUM was Rs. 0 billion and its index-fund AUM was Rs. 17 billion, as reported in the table.

**Candidate answer**: According to the table in Exhibit 16, Navi Mutual Fund is not listed. The table only provides AUM data for the following mutual funds:

*   **SBI Mutual Fund:** 1770 (ETF AUM) and 69 (Index Fund AUM)
*   **UTI Mutual Fund:** 502 (ETF AUM) and 162 (Index Fund AUM)
*   **Nippon India Mutual Fund:** 237 (ETF AUM) and 15 (Index Fund AUM)
*   **ICICI Prudential Mutual Fund:** 140 (ETF AUM) and 72 (Index Fund AUM)
*   **HDFC Mutual Fund:** 32 (ETF AUM) and 128 (Index Fund AUM)
*   **Mirae Asset Mutual Fund:** 23 (ETF AUM) and - (Index Fund AUM)

**Qwen rationale**: The predicted answer contradicts the reference by stating that Navi Mutual Fund is not listed, and it fails to provide the required values. The reference states Navi Mutual Fund's ETF AUM was Rs. 0 billion and index-fund AUM was Rs. 17 billion.

**Shadow probabilities**: wrong=0.550 partial=0.276 correct=0.175; expected level 0.625; truncated=false

### c038 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider valar-glm-5.3): In the daily rolling-return table in Exhibit 12, for the five-year investment horizon, what percentage of instances had negative returns and what was the minimum CAGR?

**Reference answer**: For the five-year horizon, 0.1% of instances had negative returns and the minimum CAGR was -1.03%.

**Candidate answer**: I found the Exhibit 12 table (Daily rolling return analysis of the Nifty 50 TR index). Here is the answer:

**For the five-year investment horizon in Exhibit 12:**

- **Percentage of instances with negative returns (<0% CAGR): 0.1%**
- **Minimum CAGR: -1.03%**

In other words, on a daily rolling-return basis, the Nifty 50 TR index produced negative five-year returns in only about 0.1% of instances (99.9% of rolling 5-year periods had returns ≥ 0% CAGR), and even the worst 5-year instance was only mildly negative at -1.03% CAGR — far less severe than the minimum CAGRs seen at shorter horizons (e.g., -15.22% for 3 years and -55.38% for 1 year).

**Qwen rationale**: The predicted answer correctly states the five-year negative-return percentage (0.1%) and minimum CAGR (-1.03%). However, it adds specific unsupported factual claims about shorter horizons (-15.22% for 3 years and -55.38% for 1 year), which are not in the reference and are not needed to answer the question.

**Shadow probabilities**: wrong=0.127 partial=0.276 correct=0.597; expected level 1.469; truncated=false

### c039 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider valar-glm-5.3): The index-performance text says that the Nifty 50 Total Return index assumes dividends are reinvested and reports a 14.10% annualized return since June 30, 1999. An analyst treats that 14.10% as price appreciation alone and adds a separate dividend return to estimate total return. Is this valid, and can the price-only annualized return be determined from the 14.10% figure alone? Explain.

**Reference answer**: No. The 14.10% is already a total-return figure incorporating price return and reinvested dividends, so adding a separate dividend return would double-count the dividend component. The price-only annualized return cannot be determined from that total-return figure alone without additional information about the dividend component or the price-return series.

**Candidate answer**: **No — the analyst's approach is not valid, and the price-only return cannot be determined from the 14.10% figure alone.**

**Why the approach is invalid (per the document):**

The index-performance text states explicitly: *"TR index assumes dividends are reinvested in the index and hence represents both Price Return (PR) and Dividend return."*

The 14.10% annualized return since June 30, 1999 is a **Total Return** figure — it already captures both price appreciation **and** the return from reinvested dividends. Treating it as price appreciation alone and then adding a separate dividend return on top would **double-count the dividend contribution**, overstating the true total return.

**Why the price-only return cannot be derived from 14.10% alone:**

The 14.10% is a single compounded total-return number. Extracting the price-only (PR) component from it would require knowing the dividend yield/compounding contribution over the period — information the document does not provide. The document's only price-return reference is the Exhibit 8 chart ("Nifty 50 Performance – Price Return Index Values, Nov'95 to May'24"), which gives no annualized price-return percentage for the since-June-30-1999 period, and no dividend yield is stated anywhere in the document.

**Conclusion:** Based on the document, the correct reading is that 14.10% **is** the total return (price + reinvested dividends) — it should be used as-is, not augmented with an additional dividend return. The price-only annualized return is not determinable from the 14.10% figure alone, because the document does not disclose the dividend component needed to strip it out.

**Qwen rationale**: The prediction correctly states that the analyst's approach is invalid because the 14.10% figure is already a total-return figure including reinvested dividends, and that adding a separate dividend return would double-count dividends. It also correctly says the price-only return cannot be derived from the 14.10% figure alone without additional information. However, it adds unsupported document-specific claims, such as that Exhibit 8 is the only price-return reference and that no dividend yield is stated anywhere, which are not in the reference and are not necessary to answer the question.

**Shadow probabilities**: wrong=0.251 partial=0.343 correct=0.405; expected level 1.154; truncated=true

### c040 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider valar-gemma-4-26b-a4b-it): Using the March 2020 and March 2024 endpoints in Exhibit 17, which grew faster in percentage terms: Nifty 50 ETF AUM or Nifty 50 index-fund AUM? Calculate the approximate percentage growth of each, rather than comparing their plotted heights or absolute increases.

**Reference answer**: Index-fund AUM grew faster in percentage terms. ETF AUM increased from Rs. 726 billion to Rs. 2,775 billion, giving (2775 - 726) / 726 × 100 ≈ 282.23% growth. Index-fund AUM increased from Rs. 53 billion to Rs. 522 billion, giving (522 - 53) / 53 × 100 ≈ 884.91% growth.

**Candidate answer**: Based on the data in Exhibit 17, here is the comparison of growth between March 2020 and the latest available endpoint (noting that the table lists "Nov-24" as the final entry, which corresponds to the March 2024 period mentioned in the text):

**1. Nifty 50 ETF AUM Growth:**
*   **March 2020:** Rs. 726 billion
*   **Nov-24 (Endpoint):** Rs. 2,775 billion
*   **Percentage Growth:** $\frac{2775 - 726}{726} \times 100 \approx \mathbf{282.23\%}$

**2. Nifty 50 Index-Fund AUM Growth:**
*   **March 2020:** Rs. 53 billion
*   **Nov-24 (Endpoint):** Rs. 522 billion
*   **Percentage Growth:** $\frac{522 - 53}{53} \times 100 \approx \mathbf{884.91\%}$

**Conclusion:**
The **Nifty 50 index-fund AUM** grew significantly faster in percentage terms (approximately 884.91%) compared to the Nifty 50 ETF AUM (approximately 282.23%).

**Qwen rationale**: The predicted answer correctly identifies index-fund AUM as growing faster and provides the same essential values and approximate growth rates as the reference. However, it adds an unsupported claim that the endpoint is 'Nov-24' and that this corresponds to the March 2024 period, which is not supported by the reference and is potentially contradictory to the requested March 2024 endpoint.

**Shadow probabilities**: wrong=0.113 partial=0.276 correct=0.610; expected level 1.497; truncated=true

### c041 — qwen: partial, shadow: partial

**Question** (nifty-50-whitepaper-2024, derived, provider local-gemma4-qat): Using the calendar-year Nifty 50 TR returns in Exhibit 10, suppose an investment was worth Rs. 100 at the start of 2008 and remained invested through the end of 2009, with no deposits or withdrawals. Did the 2009 rebound fully recover the 2008 loss? Calculate the approximate ending value and cumulative percentage return using compounded annual returns.

**Reference answer**: No. The return was -51.27% in 2008 and +77.59% in 2009. The ending value is Rs. 100 × (1 - 0.5127) × (1 + 0.7759) = approximately Rs. 86.54. The cumulative return is approximately -13.46%, so the rebound did not fully recover the loss.

**Candidate answer**: Based on the calendar-year performance chart in Exhibit 10 of the document, the Nifty 50 TR index returns for the specified years were:
*   **2008:** -51.27%
*   **2009:** 77.59%

**Calculation:**
1.  **Initial Investment:** Rs. 100
2.  **Value at the end of 2008:** Rs. 100 * (1 - 0.5127) = Rs. 100 * 0.4873 = **Rs. 48.73**
3.  **Value at the end of 2009:** Rs. 48.73 * (1 + 0.7759) = Rs. 48.73 * 1.7759 ≈ **Rs. 86.48**

**Conclusion:**
The 2009 rebound did **not** fully recover the 2008 loss. The approximate ending value of the investment was **Rs. 86.48**, representing a cumulative percentage return of approximately **-13.52%** over the two-year period.

**Qwen rationale**: The predicted answer correctly states the 2008 and 2009 returns and concludes that the rebound did not fully recover the loss. However, its compounded calculation is slightly wrong: Rs. 48.73 × 1.7759 is approximately Rs. 86.54, not Rs. 86.48, implying a cumulative return of about -13.46%, not -13.52%.

**Shadow probabilities**: wrong=0.308 partial=0.385 correct=0.308; expected level 1.000; truncated=false

### c042 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-gemma4-qat): Using the fund counts in the 'Domestic Presence' text, was Nifty 50 tracked by a larger proportion of India's equity ETFs or of its equity index funds as of March 28, 2024? Calculate both proportions from the reported counts.

**Reference answer**: Nifty 50 was tracked by a larger proportion of equity index funds. It was tracked by 18 of 152 ETFs, approximately 11.84%, and 19 of 122 index funds, approximately 15.57%.

**Candidate answer**: Based on the 'Domestic Presence' text in the document, as of March 28, 2024:

*   **Equity ETFs:** There are 114 India equity ETFs, of which 34 track the Nifty 50. This represents a proportion of approximately **29.82%** (34 / 114).
*   **Equity Index Funds:** There are 130 India equity index funds, of which 43 track the Nifty 50. This represents a proportion of approximately **33.08%** (43 / 130).

Therefore, Nifty 50 was tracked by a larger proportion of India's equity index funds (33.08%) than of its equity ETFs (29.82%).

**Qwen rationale**: Item-based: 1/5 correct, 6 hallucinated. The predicted answer correctly concludes that Nifty 50 was tracked by a larger proportion of equity index funds, but its reported counts and calculated proportions contradict the reference: ETFs should be 18 of 152 (~11.84%) and index funds 19 of 122 (~15.57%), not 34 of 114 (~29.82%) and 43 of 130 (~33.08%).

**Shadow probabilities**: wrong=0.150 partial=0.330 correct=0.520; expected level 1.370; truncated=false

### c043 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-gemma4-qat): Using the sector-by-year table in Exhibit 6, by how many percentage points did the Financial Services sector weight change between 1995 and March 28, 2024? Using the table's footnote, explain why this is not a comparison on an unchanged market-capitalization weighting basis.

**Reference answer**: The weight increased from 20.00% in 1995 to 33.53% in 2024, an increase of 13.53 percentage points. The footnote states that the 1995 weights use full market capitalization whereas the 2024 weights use free-float market capitalization, so the weighting basis changed.

**Candidate answer**: The Financial Services sector weight changed by 13.53 percentage points between 1995 and March 28, 2024 (increasing from 20.00% in 1995 to 33.53% in 2024).

This is not a comparison on an unchanged market-capitalization weighting basis because, as stated in the footnote for Exhibit 3 (which provides context for the weighting methodology used in the whitepaper), weights for 2024, 2019, and 2014 are calculated based on Free-Float market capitalization, whereas weights for 2009, 2005, and 1995 are based on full market capitalization.

**Qwen rationale**: The predicted answer correctly states the 13.53 percentage-point increase from 20.00% to 33.53% and explains the full-market-capitalization versus free-float distinction. However, it adds an unsupported source claim that the explanation comes from a footnote for Exhibit 3, rather than the requested Exhibit 6 footnote, making the answer partial despite the correct central facts.

**Shadow probabilities**: wrong=0.184 partial=0.369 correct=0.448; expected level 1.264; truncated=false

### c044 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-gemma4-qat): Using the sector-exposure table in Exhibit 4, compare Financial Services and Information Technology with their weights in the overall NSE listed-and-permitted-to-trade universe. Which is overweight and which is underweight in Nifty 50, and by how many percentage points in each case?

**Reference answer**: Financial Services is overweight: its Nifty 50 weight is 33.53% versus 27.91% in the overall universe, a difference of +5.62 percentage points. Information Technology is underweight: 13.04% versus 15.79%, a difference of -2.75 percentage points.

**Candidate answer**: Based on the sector-exposure table in Exhibit 4, the comparison between the Nifty 50 and the overall NSE listed-and-permitted-to-trade universe is as follows:

*   **Financial Services:** This sector is **overweight** in the Nifty 50 by **13.53 percentage points** (33.53% in Nifty 50 vs. 20.00% in the NSE universe).
*   **Information Technology:** This sector is **underweight** in the Nifty 50 by **1.31 percentage points** (13.69% in Nifty 50 vs. 15.00% in the NSE universe).

**Qwen rationale**: Item-based: 3/8 correct, 5 hallucinated. The predicted answer correctly identifies Financial Services as overweight and Information Technology as underweight, and it gives the correct Financial Services Nifty 50 weight of 33.53%. However, it contradicts the reference on the required magnitude and most weights: Financial Services difference is given as +13.53 pp with universe weight 20.00%, versus reference +5.62 pp and 27.91%; Information Technology is given as 13.69% versus 15.00% and -1.31 pp, versus reference 13.04%, 15.79%, and -2.75 pp.

**Shadow probabilities**: wrong=0.181 partial=0.320 correct=0.500; expected level 1.319; truncated=false

### c045 — qwen: correct, shadow: wrong

**Question** (Even OPD Policy Document, direct, provider valar-kimi-k3): Does the Even OPD plan have a waiting period?

**Reference answer**: No waiting period

**Candidate answer**: No, the Even OPD plan does not have a waiting period. According to the document:

**Waiting period: No** — "Good things come to those who can't wait. Your Even membership starts from Day 1."

**Qwen rationale**: The predicted answer correctly states that the Even OPD plan has no waiting period, matching the reference. The added statement that membership starts from Day 1 is consistent with there being no waiting period and does not introduce a substantive contradiction.

**Shadow probabilities**: wrong=0.637 partial=0.196 correct=0.167; expected level 0.530; truncated=false

### c046 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-glm-5.3): How can a member contact Even if they have questions?

**Reference answer**: 080 4749 5555, hello@even.in, +91 - 8867900461, or text your personal Even Care team on private chat

**Candidate answer**: According to the document's **"Who do I call if I have questions?"** section, a member can contact Even through:

1. **Phone:** 080 4749 5555
2. **Email:** hello@even.in
3. **Phone (alternate number):** +91 - 8867900461

Additionally, members can reach out via the **Even app** — for example, by texting their dedicated **Even Care team** on their private chat, or clicking the phone button on the app for immediate care in small emergencies (such as a broken arm or foot).

**Qwen rationale**: Item-based: 4/4 correct, 1 hallucinated. The predicted answer includes all four reference contact methods: 080 4749 5555, hello@even.in, +91 - 8867900461, and texting the personal Even Care team on private chat. However, it adds an unsupported substantive claim about clicking the phone button in the app for immediate care in small emergencies such as a broken arm or foot.

**Shadow probabilities**: wrong=0.037 partial=0.080 correct=0.882; expected level 1.845; truncated=false

### c047 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-gemma4-26b-a4b-qat): What does the managed care benefit include according to the document?

**Reference answer**: Even doctors create your unique health profile and design specialised programs to manage your health risks and wellness goals with in-house specialists

**Candidate answer**: According to the document, the managed care benefit includes:

*   **24x7 personalised healthcare:** Even doctors create a unique health profile for you and design specialised programs to improve your health and reduce the chances of hospitalisation.
*   **Health risk and wellness management:** Even doctors design specialised programs to manage your health risks and wellness goals with in-house specialists.

**Qwen rationale**: The predicted answer includes the essential reference facts: Even doctors create a unique health profile and design specialised programs to manage health risks and wellness goals with in-house specialists. However, it adds unsupported substantive claims about 24x7 personalised healthcare and reducing the chances of hospitalisation.

**Shadow probabilities**: wrong=0.040 partial=0.119 correct=0.841; expected level 1.800; truncated=false

### c048 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-glm-5.3): What happens during physiotherapy if satisfactory ADL is achieved after five sessions?

**Reference answer**: Physiotherapy will stop if satisfactory ADL is achieved after the condition is reviewed following five sessions

**Candidate answer**: According to the document, under the **Physiotherapy** benefit: "Your condition will be reviewed after five sessions and **physiotherapy will stop if satisfactory ADL is achieved**."

In other words, after five sessions your condition is reviewed, and if satisfactory ADL (activities of daily living) has been achieved, the physiotherapy sessions are discontinued — they stop at that point.

**Qwen rationale**: The predicted answer states that after five sessions the condition is reviewed and physiotherapy stops if satisfactory ADL is achieved, matching the reference answer. The expansion of ADL and rephrasing are harmless elaborations.

**Shadow probabilities**: wrong=0.100 partial=0.180 correct=0.720; expected level 1.621; truncated=false

### c049 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-kimi-k3): What is the annual OPD cover amount under the Even membership?

**Reference answer**: ₹10 lakh a year

**Candidate answer**: The annual OPD cover amount under the Even membership is **₹10 lakh a year** (₹10,00,000 per year).

According to the document, under "What makes your Even membership amazing," the "Cover for OPD" is listed as "₹10 lakh a year," which includes unlimited consultations with Even doctors and free Even-approved lab tests and consultations at recommended facilities and doctors' practices.

**Qwen rationale**: The predicted answer correctly states the annual OPD cover as ₹10 lakh a year, but it adds substantive claims about unlimited consultations and free lab tests that are not supported by the reference answer.

**Shadow probabilities**: wrong=0.080 partial=0.189 correct=0.730; expected level 1.650; truncated=false

### c050 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, direct, provider local-qwen-3.5): What is the co-pay amount for the Even OPD plan?

**Reference answer**: ₹0 co-pay (no co-payment)

**Candidate answer**: The co-pay amount for the Even OPD plan is **₹0** (zero).

**Qwen rationale**: The predicted answer states the co-pay amount is ₹0, matching the reference answer exactly in meaning.

**Shadow probabilities**: wrong=0.297 partial=0.311 correct=0.392; expected level 1.095; truncated=false

### c051 — qwen: correct, shadow: wrong

**Question** (Even OPD Policy Document, direct, provider valar-glm-5.3): What is the deductible under the Even OPD plan?

**Reference answer**: No deductible (deductible is none)

**Candidate answer**: The deductible under the Even OPD plan is **None** (zero).

As stated in the document:

> **Deductible: None**
> The only thing we deduct from your life is stress.

So there is no deductible under the Even OPD plan — no amount needs to be paid out of pocket before coverage kicks in.

**Qwen rationale**: The predicted answer correctly states that the deductible is none/zero, matching the reference. The added explanatory language and quotation do not introduce a substantive contradictory claim.

**Shadow probabilities**: wrong=0.359 partial=0.307 correct=0.334; expected level 0.975; truncated=false

### c052 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-glm-5.3): What is the first step a member should follow to use Even for consultations or lab tests?

**Reference answer**: Book a quick video consultation with our in-house doctors on the Even app, by calling our support number or texting your Even Care team

**Candidate answer**: The first step a member should follow to use Even for consultations or lab tests (OPD) is:

**Step 1 — Book a consultation with us**

As stated in the document's "How do I use Even?" section:

> "Book a quick video consultation with our in-house doctors on the Even app, by calling your support number or texting your Even Care team. Our doctors will understand your symptoms & recommend the best course of treatment."

So the member must first book a video consultation with Even's in-house doctors — via the Even app, by calling the support number, or by texting their Even Care team — so the doctors can understand their symptoms and recommend the best course of treatment.

**Qwen rationale**: The predicted answer includes the essential first step: book a quick video consultation with Even's in-house doctors via the Even app, by calling support, or by texting the Even Care team. Added details are incidental and do not contradict the reference.

**Shadow probabilities**: wrong=0.056 partial=0.157 correct=0.788; expected level 1.732; truncated=false

### c053 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-gemma-4-26b-a4b-it): What type of claims process does the Even OPD plan use?

**Reference answer**: Cashless claims process

**Candidate answer**: The Even OPD plan uses a **cashless** claims process. Using Even services comes with cashless benefits, and members can use an Even payment scanner at recommended facilities to pay for consultations and tests.

**Qwen rationale**: The predicted answer correctly states that the Even OPD plan uses a cashless claims process. However, it adds a substantive unsupported claim about members using an Even payment scanner at recommended facilities to pay for consultations and tests, which is not supported by the reference.

**Shadow probabilities**: wrong=0.049 partial=0.114 correct=0.838; expected level 1.789; truncated=false

### c054 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-gemma4-qat): Which dental services are excluded, and what is the only dental diagnostic exception?

**Reference answer**: Consultations with a general dentist are covered. Any diagnostics or treatment related to teeth or structures supporting teeth, including examinations, cleanings, implants, fillings, crowns, extractions and surgery, are not covered. Exception: dental X-rays are covered.

**Candidate answer**: Excluded dental services include any diagnostics or treatment related to teeth or structures supporting teeth, such as examinations, cleanings, implants, fillings (where appropriate), crowns, extractions, and surgery. The only dental diagnostic exception is that dental X-rays are covered.

**Qwen rationale**: Item-based: 9/9 correct, 0 hallucinated. The prediction correctly identifies the excluded dental diagnostics/treatment related to teeth or supporting structures, including examinations, cleanings, implants, fillings, crowns, extractions, and surgery, and correctly identifies dental X-rays as the only diagnostic exception. The omitted note that general dentist consultations are covered is incidental to the requested exclusion and exception, and no substantive unsupported claim is added.

**Shadow probabilities**: wrong=0.130 partial=0.215 correct=0.655; expected level 1.524; truncated=false

### c055 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider valar-glm-5.3): According to the 'About Nifty 50 Index' text, what is the index's base date, and how is each stock's weight determined?

**Reference answer**: The base date is November 3, 1995. Each stock's weight is based on its free-float market capitalization.

**Candidate answer**: According to the **'About Nifty 50 Index'** section of the document:

- **Base date:** The Nifty 50 index has a base date of **November 03, 1995**.
- **Weight determination:** The weight of each stock in the index is based on its **free-float market capitalization**.

The section also notes that the index represents the country's top 50 blue-chip companies across various sectors, and is reviewed on a semi-annual basis in March and September using 6-month average data as of January 31 and July 31 respectively.

**Qwen rationale**: The predicted answer includes both essential facts: the base date is November 3, 1995, and stock weights are based on free-float market capitalization. The additional context does not contradict the required answer.

**Shadow probabilities**: wrong=0.146 partial=0.291 correct=0.563; expected level 1.417; truncated=false

### c056 — qwen: wrong, shadow: partial

**Question** (nifty-50-whitepaper-2024, direct, provider local-gemma4-qat): According to the 'International Presence – ETFs & Index Funds' text, how many international ETFs and international index funds were based on Nifty 50 as of March 28, 2024, and what was the total AUM of each group?

**Reference answer**: There were 9 international ETFs with total AUM of USD 2,266 million and 6 international index funds with total AUM of USD 855 million.

**Candidate answer**: The search results for "International Presence – ETFs & Index Funds" did not yield a section with that exact heading in the provided snippet. However, I found a section titled "c) Passive funds on Nifty 50 Index" which contains detailed information about ETFs and Index Funds tracking the Nifty 50 index as of March 28, 2024.

According to the document:
- **Domestic Presence:** As of March 28, 2024, there are **18 ETFs** and **19 Index Funds** tracking the Nifty 50 index with a total AUM of **Rs. 3297 billion** (specifically, **Rs. 2775 billion** for Nifty 50 ETFs and **Rs. 522 billion** for Nifty 50 Index funds).

The document does not explicitly list a separate "International Presence" section with specific numbers for international funds in the retrieved text. If there is a specific section for international presence, I may need to search for "International" or "International Presence" more broadly.

**Qwen rationale**: Item-based: 0/4 correct. The predicted answer does not provide the required international figures: it omits the 9 international ETFs, USD 2,266 million ETF AUM, 6 international index funds, and USD 855 million index-fund AUM. Instead, it states the international section was not found and provides domestic ETF/index-fund figures, so the central question is not answered.

**Shadow probabilities**: wrong=0.219 partial=0.456 correct=0.326; expected level 1.107; truncated=false

### c057 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider valar-glm-5.3): According to the calendar-year performance chart in Exhibit 10, what was the Nifty 50 TR index return in 2001?

**Reference answer**: The Nifty 50 TR index return in 2001 was -15.05%.

**Candidate answer**: According to Exhibit 10 (Calendar year performance of Nifty 50 TR index), the Nifty 50 TR index return in 2001 was **-15.05%**.

**Qwen rationale**: The predicted answer contains the exact reference return of -15.05% for 2001 and adds no unsupported or contradictory substantive claims.

**Shadow probabilities**: wrong=0.148 partial=0.204 correct=0.648; expected level 1.500; truncated=false

### c058 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider valar-glm-5.3): According to the options chart in Exhibit 15, what was the average daily premium turnover of Nifty 50 index options in Q3 of FY2024, in rupees crore?

**Reference answer**: The average daily premium turnover of Nifty 50 index options in Q3 of FY2024 was Rs. 6,796 crore.

**Candidate answer**: According to Exhibit 15 ("Average Daily Premium Turnover of the Nifty 50 Index Option on NSE's derivative segment in FY 2024"), the average daily premium turnover of Nifty 50 index options in Q3 of FY2024 was **Rs. 6,796 crore**.

For context, the full exhibit shows: Q1 — Rs. 8,286 Cr; Q2 — Rs. 8,448 Cr; Q3 — Rs. 6,796 Cr; Q4 — Rs. 12,257 Cr.

**Qwen rationale**: The predicted answer contains the exact required value, Rs. 6,796 crore, but adds additional quarterly turnover figures that are not supported by the reference answer and are not needed to answer the question.

**Shadow probabilities**: wrong=0.161 partial=0.346 correct=0.493; expected level 1.332; truncated=false

### c059 — qwen: wrong, shadow: wrong

**Question** (nifty-50-whitepaper-2024, direct, provider local-gemma4-qat): According to the table in Exhibit 16, what were Navi Mutual Fund's Nifty 50 ETF AUM and index-fund AUM as of March 28, 2024, in rupees billion?

**Reference answer**: Navi Mutual Fund's ETF AUM was Rs. 0 billion and its index-fund AUM was Rs. 17 billion, as reported in the table.

**Candidate answer**: According to the table in Exhibit 16, as of March 28, 2024, Navi Mutual Fund's Nifty 50 ETF AUM was not listed in the table, and its index-fund AUM was also not listed.

Wait, let me re-examine the table in Exhibit 16.
The table lists:
1. SBI Mutual Fund
2. UTI Mutual Fund
3. Nippon India Mutual Fund
4. ICICI Prudential Mutual Fund
5. HDFC Mutual Fund
6. Mirae Asset Mutual Fund

Navi Mutual Fund is not listed in the table provided in Exhibit 16.

**Qwen rationale**: The predicted answer does not provide the required AUM values and instead claims Navi Mutual Fund was not listed in the table, contradicting the reference answer that gives ETF AUM of Rs. 0 billion and index-fund AUM of Rs. 17 billion.

**Shadow probabilities**: wrong=0.524 partial=0.280 correct=0.195; expected level 0.671; truncated=false

### c060 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider valar-kimi-k3): In the daily rolling-return table in Exhibit 12, for the five-year investment horizon, what percentage of instances had negative returns and what was the minimum CAGR?

**Reference answer**: For the five-year horizon, 0.1% of instances had negative returns and the minimum CAGR was -1.03%.

**Candidate answer**: I found the Exhibit 12 table. For the five-year investment horizon row:

According to Exhibit 12 (Daily rolling return analysis of the Nifty 50 TR index), for the **5-year investment horizon**:

- **Percentage of instances with negative returns (<0% CAGR):** **0.1%**
- **Minimum CAGR:** **-1.03%**

(For context, the same row shows 99.9% of instances had returns ≥0%, with a maximum CAGR of 47.21%, a median of 13.34%, and an average of 15.33%.)

**Qwen rationale**: The two required facts are correct: 0.1% negative instances and minimum CAGR of -1.03%. However, the answer adds unsupported substantive statistics (maximum, median, and average CAGR) not verified by the reference.

**Shadow probabilities**: wrong=0.115 partial=0.224 correct=0.662; expected level 1.547; truncated=false

### c061 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider valar-kimi-k3): The index-performance text says that the Nifty 50 Total Return index assumes dividends are reinvested and reports a 14.10% annualized return since June 30, 1999. An analyst treats that 14.10% as price appreciation alone and adds a separate dividend return to estimate total return. Is this valid, and can the price-only annualized return be determined from the 14.10% figure alone? Explain.

**Reference answer**: No. The 14.10% is already a total-return figure incorporating price return and reinvested dividends, so adding a separate dividend return would double-count the dividend component. The price-only annualized return cannot be determined from that total-return figure alone without additional information about the dividend component or the price-return series.

**Candidate answer**: **No, the analyst's approach is not valid, and no, the price-only annualized return cannot be determined from the 14.10% figure alone.**

**Why the analyst's approach is invalid:**

The document explicitly states: *"TR index assumes dividends are reinvested in the index and hence represents both Price Return (PR) and Dividend return."* The 14.10% annualized return since June 30, 1999 is therefore already a **total return** figure — it includes both price appreciation and reinvested dividends. Treating the 14.10% as price appreciation alone and then adding a separate dividend return on top would **double-count the dividend component**, overstating the true total return.

**Why the price-only return cannot be derived from the 14.10% figure alone:**

The 14.10% is a single compounded (annualized) number that blends the price-return and dividend-reinvestment components together. The document provides no separate breakdown of how much of the 14.10% came from price appreciation versus dividends, nor does it provide the corresponding price-return (PR) index annualized figure for the same period. Without an independent dividend-yield series or the PR index values, there is no way to decompose the 14.10% into its price-only component. (Note also that Exhibit 8 in the document shows the *Price Return* index values separately from Nov'95 to May'24 — so the price-only performance would have to be computed from that PR index series, not extracted from the TR figure.)

**Qwen rationale**: The predicted answer states all essential facts: the analyst's approach is invalid because the 14.10% figure is already a total-return figure including reinvested dividends, adding a separate dividend return would double-count dividends, and the price-only annualized return cannot be determined from the 14.10% figure alone without additional information. The extra exhibit reference is incidental and does not introduce a contradiction or change the answer.

**Shadow probabilities**: wrong=0.242 partial=0.349 correct=0.410; expected level 1.168; truncated=true

### c062 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider valar-kimi-k3): Using the March 2020 and March 2024 endpoints in Exhibit 17, which grew faster in percentage terms: Nifty 50 ETF AUM or Nifty 50 index-fund AUM? Calculate the approximate percentage growth of each, rather than comparing their plotted heights or absolute increases.

**Reference answer**: Index-fund AUM grew faster in percentage terms. ETF AUM increased from Rs. 726 billion to Rs. 2,775 billion, giving (2775 - 726) / 726 × 100 ≈ 282.23% growth. Index-fund AUM increased from Rs. 53 billion to Rs. 522 billion, giving (522 - 53) / 53 × 100 ≈ 884.91% growth.

**Candidate answer**: The 'Domestic Presence' text confirms the March 28, 2024 endpoint values: Nifty 50 ETF AUM of Rs. 2,775 billion and Nifty 50 index fund AUM of Rs. 522 billion (matching the last row of Exhibit 17, whose "Nov-24" label appears to be a typo for Mar-24, consistent with the exhibit's "last 3 years" title).

**Answer: Nifty 50 index-fund AUM grew much faster in percentage terms.**

Using the Exhibit 17 endpoints (March 2020 → March 2024):

- **Nifty 50 ETF AUM:** Rs. 726 billion → Rs. 2,775 billion
  - Growth = (2,775 − 726) / 726 = 2,049 / 726 ≈ **+282%** (about 3.8× the starting value)

- **Nifty 50 index-fund AUM:** Rs. 53 billion → Rs. 522 billion
  - Growth = (522 − 53) / 53 = 469 / 53 ≈ **+885%** (about 9.8× the starting value)

So while ETFs added far more in absolute terms (Rs. 2,049 billion vs. Rs. 469 billion), the **index-fund AUM grew roughly 885%** from its much smaller base — more than three times the ETF growth rate of about **282%** over the same period.

**Qwen rationale**: Item-based: 5/5 correct, 1 hallucinated. The predicted answer correctly identifies index-fund AUM as growing faster and gives the required endpoint values and approximate growth rates: ETF ~282% and index fund ~885%. However, it adds unsupported claims about a 'Domestic Presence' text, a March 28 endpoint date, and Exhibit 17's 'Nov-24' label being a typo for Mar-24, which are not supported by the reference and are not needed for the answer.

**Shadow probabilities**: wrong=0.098 partial=0.232 correct=0.670; expected level 1.571; truncated=true

### c063 — qwen: partial, shadow: partial

**Question** (nifty-50-whitepaper-2024, derived, provider local-gemma4-qat): Using the calendar-year Nifty 50 TR returns in Exhibit 10, suppose an investment was worth Rs. 100 at the start of 2008 and remained invested through the end of 2009, with no deposits or withdrawals. Did the 2009 rebound fully recover the 2008 loss? Calculate the approximate ending value and cumulative percentage return using compounded annual returns.

**Reference answer**: No. The return was -51.27% in 2008 and +77.59% in 2009. The ending value is Rs. 100 × (1 - 0.5127) × (1 + 0.7759) = approximately Rs. 86.54. The cumulative return is approximately -13.46%, so the rebound did not fully recover the loss.

**Candidate answer**: Based on the calendar-year performance chart in Exhibit 10 of the document, the Nifty 50 TR index returns for the relevant years were:
*   **2008:** -51.27%
*   **2009:** 77.59%

**Calculation:**
1.  **Initial Investment:** Rs. 100
2.  **Value at the end of 2008:**
    Rs. 100 * (1 - 0.5127) = Rs. 100 * 0.4873 = **Rs. 48.73**
3.  **Value at the end of 2009:**
    Rs. 48.73 * (1 + 0.7759) = Rs. 48.73 * 1.7759 ≈ **Rs. 86.48**

**Conclusion:**
The 2009 rebound did **not** fully recover the 2008 loss. The approximate ending value of the investment was **Rs. 86.48**, representing a cumulative percentage return of approximately **-13.52%** over the two-year period.

**Qwen rationale**: The predicted answer correctly states that the rebound did not fully recover the loss and uses the correct 2008 and 2009 returns. However, its approximate ending value and cumulative return are slightly inaccurate: the correct compounded ending value is about Rs. 86.54 and the cumulative return about -13.46%, not Rs. 86.48 and -13.52%.

**Shadow probabilities**: wrong=0.315 partial=0.388 correct=0.298; expected level 0.983; truncated=true

### c064 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider valar-glm-5.3): Using the fund counts in the 'Domestic Presence' text, was Nifty 50 tracked by a larger proportion of India's equity ETFs or of its equity index funds as of March 28, 2024? Calculate both proportions from the reported counts.

**Reference answer**: Nifty 50 was tracked by a larger proportion of equity index funds. It was tracked by 18 of 152 ETFs, approximately 11.84%, and 19 of 122 index funds, approximately 15.57%.

**Candidate answer**: **Nifty 50 was tracked by a larger proportion of India's equity index funds than of its equity ETFs as of March 28, 2024.**

**Reported counts from the 'Domestic Presence' text:**
- Total equity ETFs in India: **152**
- Total equity index funds in India: **122**
- ETFs tracking the Nifty 50: **18**
- Index funds tracking the Nifty 50: **19**

**Proportion calculations:**

- **ETFs:** 18 ÷ 152 = **≈ 11.84%** of India's equity ETFs track the Nifty 50
- **Index funds:** 19 ÷ 122 = **≈ 15.57%** of India's equity index funds track the Nifty 50

**Conclusion:** The proportion of equity index funds tracking the Nifty 50 (≈ 15.6%) exceeds the proportion of equity ETFs tracking it (≈ 11.8%) by roughly **3.7 percentage points**. So while the Nifty 50 is the dominant benchmark in both categories by AUM (49% of total equity ETF AUM and 50% of total equity index fund AUM), it is tracked by a relatively larger share of index funds than of ETFs when measured by fund count.

**Qwen rationale**: The predicted answer correctly states that Nifty 50 was tracked by a larger proportion of equity index funds and gives the required counts and proportions: 18 of 152 ETFs (about 11.84%) and 19 of 122 index funds (about 15.57%). However, it adds unsupported AUM claims (49% of total equity ETF AUM and 50% of total equity index fund AUM), which are substantive and not verified by the reference.

**Shadow probabilities**: wrong=0.130 partial=0.289 correct=0.581; expected level 1.451; truncated=false

### c065 — qwen: partial, shadow: partial

**Question** (nifty-50-whitepaper-2024, derived, provider valar-gemma-4-26b-a4b-it): Using the sector-by-year table in Exhibit 6, by how many percentage points did the Financial Services sector weight change between 1995 and March 28, 2024? Using the table's footnote, explain why this is not a comparison on an unchanged market-capitalization weighting basis.

**Reference answer**: The weight increased from 20.00% in 1995 to 33.53% in 2024, an increase of 13.53 percentage points. The footnote states that the 1995 weights use full market capitalization whereas the 2024 weights use free-float market capitalization, so the weighting basis changed.

**Candidate answer**: Between 1995 and March 28, 2024, the weight of the Financial Services sector changed by 13.53 percentage points (decreasing from 20.00% in 1995 to 33.53% in 2024, according to the values in Exhibit 6). 

*Correction based on the table values:* The weight in 1995 was 20.00% and in 2024 it was 33.53%. This is an increase of 13.53 percentage points.

According to the footnote for Exhibit 6, this is not a comparison on an unchanged market-capitalization weighting basis because the weights are based on the free-float market capitalization of the constituent stocks.

**Qwen rationale**: The predicted answer ultimately gives the correct change, 13.53 percentage points, and correctly identifies the 1995 and 2024 weights. However, it initially describes the change as decreasing despite the values rising, and its footnote explanation is incomplete: it says the weights are based on free-float market capitalization but does not state the required distinction that 1995 weights use full market capitalization while 2024 weights use free-float market capitalization.

**Shadow probabilities**: wrong=0.275 partial=0.425 correct=0.299; expected level 1.024; truncated=false

### c066 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-gemma4-qat): Using the sector-exposure table in Exhibit 4, compare Financial Services and Information Technology with their weights in the overall NSE listed-and-permitted-to-trade universe. Which is overweight and which is underweight in Nifty 50, and by how many percentage points in each case?

**Reference answer**: Financial Services is overweight: its Nifty 50 weight is 33.53% versus 27.91% in the overall universe, a difference of +5.62 percentage points. Information Technology is underweight: 13.04% versus 15.79%, a difference of -2.75 percentage points.

**Candidate answer**: Based on the sector-exposure table in Exhibit 4 of the document:

*   **Financial Services:**
    *   **Nifty 50 Weight:** 33.53%
    *   **NSE Universe Weight:** 28.44%
    *   **Comparison:** The Financial Services sector is **overweight** in the Nifty 50 by **5.09 percentage points**.

*   **Information Technology:**
    *   **Nifty 50 Weight:** 13.31%
    *   **NSE Universe Weight:** 14.51%
    *   **Comparison:** The Information Technology sector is **underweight** in the Nifty 50 by **1.20 percentage points**.

**Qwen rationale**: Item-based: 3/8 correct, 5 hallucinated. The predicted answer correctly identifies Financial Services as overweight and Information Technology as underweight, and it matches the reference Nifty 50 weight for Financial Services. However, it contradicts the reference on the essential quantitative details: Financial Services universe weight and difference (28.44% and 5.09 pp vs 27.91% and 5.62 pp), and Information Technology Nifty weight, universe weight, and difference (13.31%, 14.51%, 1.20 pp vs 13.04%, 15.79%, -2.75 pp).

**Shadow probabilities**: wrong=0.192 partial=0.322 correct=0.486; expected level 1.293; truncated=false

### c067 — qwen: correct, shadow: wrong

**Question** (Even OPD Policy Document, direct, provider local-gemma4-26b-a4b-qat): Does the Even OPD plan have a waiting period?

**Reference answer**: No waiting period

**Candidate answer**: No, the Even OPD plan does not have a waiting period; membership starts from Day 1.

**Qwen rationale**: The predicted answer correctly states that the Even OPD plan has no waiting period. The added statement that membership starts from Day 1 is a clear equivalent explanation of no waiting period and does not introduce a substantive contradiction.

**Shadow probabilities**: wrong=0.428 partial=0.308 correct=0.264; expected level 0.836; truncated=false

### c068 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-gemma4-qat): How can a member contact Even if they have questions?

**Reference answer**: 080 4749 5555, hello@even.in, +91 - 8867900461, or text your personal Even Care team on private chat

**Candidate answer**: A member can contact Even in the following ways:

*   **Phone:** 080 4749 5555
*   **Email:** hello@even.in
*   **WhatsApp/Mobile:** +91 - 8867900461
*   **Private Chat:** Members can text their dedicated Even Care team on their private chat any time they need assistance with consultations, emergencies, or membership questions.
*   **App:** Members can click the phone button on the app to contact Even directly for immediate care in cases of small emergencies (e.g., a broken arm or foot).

**Qwen rationale**: Item-based: 4/4 correct, 1 hallucinated. The predicted answer includes all four reference contact methods, but adds an unsupported substantive claim about contacting Even through an app phone button for immediate care in small emergencies.

**Shadow probabilities**: wrong=0.076 partial=0.206 correct=0.718; expected level 1.641; truncated=false

### c069 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-glm-5.3): What does the managed care benefit include according to the document?

**Reference answer**: Even doctors create your unique health profile and design specialised programs to manage your health risks and wellness goals with in-house specialists

**Candidate answer**: According to the document, the managed care benefit includes:

**Managed care: 24x7 personalised healthcare** — Even doctors create your unique health profile and design specialised programs to improve your health and reduce the chances of hospitalisation.

The document further describes it in the "What's Included?" table as: Even doctors create your unique health profile and design specialised programs to **manage your health risks and wellness goals with in-house specialists**.

**Qwen rationale**: The predicted answer includes the reference fact verbatim, but adds unverified substantive claims that managed care is '24x7 personalised healthcare' and that the programs 'improve your health and reduce the chances of hospitalisation'. These are not supported by the reference answer.

**Shadow probabilities**: wrong=0.046 partial=0.142 correct=0.812; expected level 1.766; truncated=false

### c070 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-glm-5.3): What happens during physiotherapy if satisfactory ADL is achieved after five sessions?

**Reference answer**: Physiotherapy will stop if satisfactory ADL is achieved after the condition is reviewed following five sessions

**Candidate answer**: According to the document, under the Physiotherapy benefit: **your condition will be reviewed after five sessions, and physiotherapy will stop if satisfactory ADL (Activities of Daily Living) is achieved.**

In other words, once the review after five sessions confirms that you have achieved satisfactory ADL, the physiotherapy sessions are discontinued.

**Qwen rationale**: The predicted answer states the essential facts: after five sessions the condition is reviewed, and if satisfactory ADL is achieved, physiotherapy stops. No substantive unsupported or contradictory claims are added.

**Shadow probabilities**: wrong=0.136 partial=0.242 correct=0.623; expected level 1.487; truncated=false

### c071 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-glm-5.3): What is the annual OPD cover amount under the Even membership?

**Reference answer**: ₹10 lakh a year

**Candidate answer**: The annual OPD cover amount under the Even membership is **₹10 lakh a year** (₹1,000,000 per year).

As stated in the document under "What makes your Even membership amazing": "Cover for OPD: ₹10 lakh a year — Every hypochondriac's dream come true! Get unlimited consultations with Even doctors and free Even-approved lab tests and consultations at recommended facilities and doctor's practices."

**Qwen rationale**: The predicted answer contains the exact required annual OPD cover amount, ₹10 lakh a year. The additional context does not contradict the reference and is treated as surrounding elaboration for an exact-value question.

**Shadow probabilities**: wrong=0.099 partial=0.205 correct=0.696; expected level 1.596; truncated=false

### c072 — qwen: correct, shadow: wrong

**Question** (Even OPD Policy Document, direct, provider valar-kimi-k3): What is the co-pay amount for the Even OPD plan?

**Reference answer**: ₹0 co-pay (no co-payment)

**Candidate answer**: The co-pay amount for the Even OPD plan is **₹0**.

As stated in the document: "Co-pay: ₹0 — Co-pay? No way. You've done your bit by paying us the subscription, we'll hold our end of the bargain."

**Qwen rationale**: The predicted answer states the exact required co-pay amount, ₹0, matching the reference. The added quotation is contextual and does not introduce a substantive unsupported or contradictory claim affecting the answer.

**Shadow probabilities**: wrong=0.386 partial=0.355 correct=0.260; expected level 0.874; truncated=false

### c073 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, direct, provider local-gemma4-26b-a4b-qat): What is the deductible under the Even OPD plan?

**Reference answer**: No deductible (deductible is none)

**Candidate answer**: The deductible under the Even OPD plan is None.

**Qwen rationale**: The predicted answer states the deductible is None, which matches the reference answer's essential fact that there is no deductible.

**Shadow probabilities**: wrong=0.169 partial=0.215 correct=0.615; expected level 1.446; truncated=false

### c074 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-gemma4-26b-a4b-qat): What is the first step a member should follow to use Even for consultations or lab tests?

**Reference answer**: Book a quick video consultation with our in-house doctors on the Even app, by calling our support number or texting your Even Care team

**Candidate answer**: The first step a member should follow to use Even for consultations or lab tests is to book a consultation with Even doctors. This can be done by booking a quick video consultation on the Even app, calling the support number, or texting the Even Care team.

**Qwen rationale**: The predicted answer includes the essential first step and all referenced options: booking a quick video consultation with Even/in-house doctors on the Even app, calling support, or texting the Even Care team. It adds no substantive unsupported or contradictory claims.

**Shadow probabilities**: wrong=0.056 partial=0.142 correct=0.803; expected level 1.747; truncated=false

### c075 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, direct, provider local-gemma4-qat): What type of claims process does the Even OPD plan use?

**Reference answer**: Cashless claims process

**Candidate answer**: The Even OPD plan uses a **cashless** claims process. Using an Even service comes with cashless benefits, where users can call Even for consultations and tests, and the company will recommend facilities where cashless services can be used as per the insurer’s T&Cs.

**Qwen rationale**: The predicted answer correctly identifies the claims process as cashless, but it adds unsupported operational details about calling Even for consultations and tests and receiving facility recommendations, which go beyond the reference answer.

**Shadow probabilities**: wrong=0.057 partial=0.139 correct=0.804; expected level 1.746; truncated=false

### c076 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-kimi-k3): Which dental services are excluded, and what is the only dental diagnostic exception?

**Reference answer**: Consultations with a general dentist are covered. Any diagnostics or treatment related to teeth or structures supporting teeth, including examinations, cleanings, implants, fillings, crowns, extractions and surgery, are not covered. Exception: dental X-rays are covered.

**Candidate answer**: Based on the document's "What's Excluded?" section:

**Excluded dental services:** The plan covers consultations only with a general dentist. Any diagnostics or treatment related to teeth or structures supporting teeth are not covered, including:
- Examinations
- Cleanings
- Implants
- Fillings (where appropriate)
- Crowns
- Extractions
- Surgery

**The only dental diagnostic exception:** Dental X-rays are covered.

**Qwen rationale**: Item-based: 10/10 correct, 0 hallucinated. The predicted answer lists the excluded dental diagnostics/treatment categories and specific services matching the reference, and correctly identifies dental X-rays as the only diagnostic exception. The added phrasing does not introduce a substantive contradiction.

**Shadow probabilities**: wrong=0.160 partial=0.247 correct=0.594; expected level 1.434; truncated=false

### c077 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-qwen-3.5): According to the 'About Nifty 50 Index' text, what is the index's base date, and how is each stock's weight determined?

**Reference answer**: The base date is November 3, 1995. Each stock's weight is based on its free-float market capitalization.

**Candidate answer**: Based on the "About Nifty 50 Index" section in the document:

**Base Date:** November 03, 1995

**Weight Determination:** Each stock's weight is based on its **free-float market capitalization**.

**Qwen rationale**: The predicted answer correctly states the base date as November 03, 1995 and that each stock's weight is based on free-float market capitalization, matching the reference answer with no unsupported or contradictory claims.

**Shadow probabilities**: wrong=0.229 partial=0.372 correct=0.399; expected level 1.170; truncated=false

### c078 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider valar-glm-5.3): According to the 'International Presence – ETFs & Index Funds' text, how many international ETFs and international index funds were based on Nifty 50 as of March 28, 2024, and what was the total AUM of each group?

**Reference answer**: There were 9 international ETFs with total AUM of USD 2,266 million and 6 international index funds with total AUM of USD 855 million.

**Candidate answer**: According to the **'International Presence – ETFs & Index Funds'** section of the document:

As of March 28, 2024:

- **International ETFs:** There were **9 international ETFs** based on the Nifty 50, with a total AUM of **USD 2,266 Mn** (million).
- **International index funds:** There were **6 international index funds** based on the Nifty 50, with a total AUM of **USD 855 Mn** (million).

These figures are supported by Exhibit 18, which lists the individual issuers — the 9 ETFs (led by iShares/BlackRock with USD 869 Mn) and the 6 index funds (led by Daiwa Asset Management with USD 729 Mn).

**Qwen rationale**: Item-based: 4/4 correct, 3 hallucinated. All required facts are present: 9 international ETFs with total AUM USD 2,266 million and 6 international index funds with total AUM USD 855 million. However, the answer adds unverified substantive claims about Exhibit 18 and leading issuers/AUM (iShares/BlackRock USD 869 million; Daiwa Asset Management USD 729 million) that are not supported by the reference.

**Shadow probabilities**: wrong=0.110 partial=0.243 correct=0.648; expected level 1.538; truncated=false

### c079 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-ornith-1.5-9b-uncensored): According to the calendar-year performance chart in Exhibit 10, what was the Nifty 50 TR index return in 2001?

**Reference answer**: The Nifty 50 TR index return in 2001 was -15.05%.

**Candidate answer**: According to Exhibit 10 (Calendar year performance of Nifty 50 TR index), the Nifty 50 TR index return in **2001 was −15.05%**.

**Qwen rationale**: The predicted answer states the exact reference return of -15.05% for 2001, with no substantive unsupported or contradictory claims.

**Shadow probabilities**: wrong=0.128 partial=0.206 correct=0.666; expected level 1.538; truncated=false

### c080 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-ornith-1.5-9b-uncensored): According to the options chart in Exhibit 15, what was the average daily premium turnover of Nifty 50 index options in Q3 of FY2024, in rupees crore?

**Reference answer**: The average daily premium turnover of Nifty 50 index options in Q3 of FY2024 was Rs. 6,796 crore.

**Candidate answer**: According to Exhibit 15 ("Average Daily Premium Turnover of the Nifty 50 Index Option on NSE's derivative segment in FY 2024"), the average daily premium turnover of Nifty 50 index options in **Q3 of FY2024 was Rs. 6,796 crore**.

**Qwen rationale**: The predicted answer states the exact required value, Rs. 6,796 crore, matching the reference. The added exhibit description is contextual and does not introduce a substantive contradiction.

**Shadow probabilities**: wrong=0.176 partial=0.348 correct=0.475; expected level 1.299; truncated=false

### c081 — qwen: wrong, shadow: wrong

**Question** (nifty-50-whitepaper-2024, direct, provider local-qwen-3.5): According to the table in Exhibit 16, what were Navi Mutual Fund's Nifty 50 ETF AUM and index-fund AUM as of March 28, 2024, in rupees billion?

**Reference answer**: Navi Mutual Fund's ETF AUM was Rs. 0 billion and its index-fund AUM was Rs. 17 billion, as reported in the table.

**Candidate answer**: Based on Exhibit 16 in the document, **Navi Mutual Fund** is not listed as one of the mutual funds tracking the Nifty 50 index. The table includes entries for SBI Mutual Fund, UTI Mutual Fund, Nippon India Mutual Fund, ICICI Prudential Mutual Fund, HDFC Mutual Fund, Mirae Asset Mutual Fund, and others up to Baroda BNP Paribas Mutual Fund (row 21), but Navi Mutual Fund does not appear in the provided data.

Therefore, according to the document, **Navi Mutual Fund's Nifty 50 ETF AUM and index-fund AUM as of March 28, 2024 are not reported** in Exhibit 16.

**Qwen rationale**: The predicted answer contradicts the reference by stating that Navi Mutual Fund is not listed and its AUM values are not reported, whereas the reference gives ETF AUM of Rs. 0 billion and index-fund AUM of Rs. 17 billion.

**Shadow probabilities**: wrong=0.407 partial=0.355 correct=0.238; expected level 0.832; truncated=false

### c082 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-qwen-3.5): In the daily rolling-return table in Exhibit 12, for the five-year investment horizon, what percentage of instances had negative returns and what was the minimum CAGR?

**Reference answer**: For the five-year horizon, 0.1% of instances had negative returns and the minimum CAGR was -1.03%.

**Candidate answer**: For the five-year investment horizon in Exhibit 12, **0.1%** of instances had negative returns and the minimum CAGR was **-1.03%**.

**Qwen rationale**: The predicted answer states both essential facts exactly: 0.1% of instances had negative returns and the minimum CAGR was -1.03% for the five-year horizon. There are no unsupported or contradictory claims.

**Shadow probabilities**: wrong=0.067 partial=0.124 correct=0.809; expected level 1.742; truncated=false

### c083 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-qwen-3.5): The index-performance text says that the Nifty 50 Total Return index assumes dividends are reinvested and reports a 14.10% annualized return since June 30, 1999. An analyst treats that 14.10% as price appreciation alone and adds a separate dividend return to estimate total return. Is this valid, and can the price-only annualized return be determined from the 14.10% figure alone? Explain.

**Reference answer**: No. The 14.10% is already a total-return figure incorporating price return and reinvested dividends, so adding a separate dividend return would double-count the dividend component. The price-only annualized return cannot be determined from that total-return figure alone without additional information about the dividend component or the price-return series.

**Candidate answer**: Based on the document, here is the answer:

**No, this approach is not valid.** The document explicitly states that "The TR index assumes dividends are reinvested in the index and hence represents both Price Return (PR) and Dividend return." This means the 14.10% annualized figure already includes both price appreciation AND dividend returns combined—it is a total return measure, not a price-only measure.

**No, the price-only annualized return cannot be determined from the 14.10% figure alone.** The document provides only the combined Total Return (TR) index value of 14.10%. It does not separately report or provide any information about what portion of that return is attributable to price appreciation versus dividends. Without additional data breaking down the components, it is impossible to isolate the price-only component from this single figure.

In summary: Treating the 14.10% as price-only and adding separate dividends would result in double-counting returns, since the TR index already incorporates both sources of return through dividend reinvestment.

**Qwen rationale**: The predicted answer states that the approach is invalid because the 14.10% figure is already a total-return figure including price appreciation and reinvested dividends, so adding dividends separately would double-count. It also correctly says the price-only annualized return cannot be determined from the 14.10% figure alone without additional component data. No contradictory or unsupported substantive claims are present.

**Shadow probabilities**: wrong=0.135 partial=0.227 correct=0.638; expected level 1.503; truncated=false

### c084 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-qwen-3.5): Using the March 2020 and March 2024 endpoints in Exhibit 17, which grew faster in percentage terms: Nifty 50 ETF AUM or Nifty 50 index-fund AUM? Calculate the approximate percentage growth of each, rather than comparing their plotted heights or absolute increases.

**Reference answer**: Index-fund AUM grew faster in percentage terms. ETF AUM increased from Rs. 726 billion to Rs. 2,775 billion, giving (2775 - 726) / 726 × 100 ≈ 282.23% growth. Index-fund AUM increased from Rs. 53 billion to Rs. 522 billion, giving (522 - 53) / 53 × 100 ≈ 884.91% growth.

**Candidate answer**: Based on Exhibit 17 ("Trend in AUM of the ETFs and Index Funds linked to Nifty 50 index for last 3 years") in the document:

**Data Points:**
- **March 2020:**
  - Nifty 50 ETF AUM: Rs. 726 billion
  - Nifty 50 Index Fund AUM: Rs. 53 billion
  
- **November 2024** (the latest data point in the table):
  - Nifty 50 ETF AUM: Rs. 2,775 billion
  - Nifty 50 Index Fund AUM: Rs. 522 billion

*(Note: The table's last entry is November 2024 rather than March 2024)*

**Percentage Growth Calculations:**

1. **Nifty 50 ETF AUM:**
   - Growth = (2,775 - 726) / 726 × 100
   - Growth = 2,049 / 726 × 100 ≈ **282%**

2. **Nifty 50 Index Fund AUM:**
   - Growth = (522 - 53) / 53 × 100
   - Growth = 469 / 53 × 100 ≈ **885%**

**Answer:** The **Nifty 50 index-fund AUM grew faster** in percentage terms. It increased by approximately **885%**, compared to the ETF AUM's growth of approximately **282%** between March 2020 and November 2024.

**Qwen rationale**: Item-based: 5/5 correct, 1 hallucinated. The predicted answer correctly identifies that index-fund AUM grew faster and gives the correct approximate growth rates (ETF about 282%, index fund about 885%) using the same AUM values. However, it substitutes or asserts a November 2024 endpoint instead of the requested March 2024 endpoint, which is a substantive unsupported/contradicted claim about the period.

**Shadow probabilities**: wrong=0.187 partial=0.318 correct=0.496; expected level 1.309; truncated=true

### c085 — qwen: partial, shadow: wrong

**Question** (nifty-50-whitepaper-2024, derived, provider local-gemma4-qat): Using the calendar-year Nifty 50 TR returns in Exhibit 10, suppose an investment was worth Rs. 100 at the start of 2008 and remained invested through the end of 2009, with no deposits or withdrawals. Did the 2009 rebound fully recover the 2008 loss? Calculate the approximate ending value and cumulative percentage return using compounded annual returns.

**Reference answer**: No. The return was -51.27% in 2008 and +77.59% in 2009. The ending value is Rs. 100 × (1 - 0.5127) × (1 + 0.7759) = approximately Rs. 86.54. The cumulative return is approximately -13.46%, so the rebound did not fully recover the loss.

**Candidate answer**: To determine if the 2009 rebound fully recovered the 2008 loss, I will use the calendar-year Nifty 50 TR returns from Exhibit 10 in the provided document.

**Data from Exhibit 10:**
*   **2008 Return:** -51.27%
*   **2009 Return:** 77.59%

**Calculations:**
1.  **Initial Investment:** Rs. 100 at the start of 2008.
2.  **Value at the end of 2008:**
    *   $100 \times (1 - 0.5127) = 100 \times 0.4873 = \text{Rs. } 48.73$
3.  **Value at the end of 2009:**
    *   $48.73 \times (1 + 0.7759) = 48.73 \times 1.7759 \approx \text{Rs. } 86.48$
4.  **Cumulative Percentage Return:**
    *   $\frac{86.48 - 100}{100} \times 100 = -13.52\%$

**Conclusion:**
The 2009 rebound did **not** fully recover the 2008 loss. The approximate ending value of the investment was **Rs. 86.48**, resulting in a cumulative percentage return of approximately **-13.52%**.

**Qwen rationale**: The predicted answer correctly states the 2008 and 2009 returns and concludes that the rebound did not fully recover the loss. However, its computed ending value and cumulative return (Rs. 86.48 and -13.52%) are arithmetically inconsistent with the given returns; the correct approximate values are Rs. 86.54 and -13.46%.

**Shadow probabilities**: wrong=0.385 partial=0.364 correct=0.251; expected level 0.866; truncated=true

### c086 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider valar-glm-5.3): Using the fund counts in the 'Domestic Presence' text, was Nifty 50 tracked by a larger proportion of India's equity ETFs or of its equity index funds as of March 28, 2024? Calculate both proportions from the reported counts.

**Reference answer**: Nifty 50 was tracked by a larger proportion of equity index funds. It was tracked by 18 of 152 ETFs, approximately 11.84%, and 19 of 122 index funds, approximately 15.57%.

**Candidate answer**: I found the 'Domestic Presence' text (lines 326-330). It states: "Out of these 274 passive funds, there are 152 ETFs and 122 index funds tracking the equity indices... There are 37 passive funds (18 ETFs and 19 index funds) tracking the Nifty 50 index..."

**Answer: Nifty 50 was tracked by a larger proportion of India's equity index funds than of its equity ETFs as of March 28, 2024.**

**Calculations from the reported counts:**

- **Proportion of equity ETFs tracking Nifty 50:** 18 out of 152 equity ETFs
  - 18 ÷ 152 ≈ **11.84%** (roughly 1 in 8.4 ETFs)

- **Proportion of equity index funds tracking Nifty 50:** 19 out of 122 equity index funds
  - 19 ÷ 122 ≈ **15.57%** (roughly 1 in 6.4 index funds)

**Conclusion:** Although more ETFs than index funds track the Nifty 50 in absolute terms (18 vs. 19 — actually slightly fewer ETFs), relative to the size of each category, the Nifty 50 is tracked by a larger share of equity **index funds** (≈15.57%) than of equity **ETFs** (≈11.84%) — a difference of about 3.7 percentage points. This is because the total pool of equity ETFs (152) is much larger than the pool of equity index funds (122), so the 18 Nifty 50 ETFs represent a smaller slice of their category than the 19 Nifty 50 index funds do of theirs.

**Qwen rationale**: Item-based: 3/3 correct, 1 hallucinated. The predicted answer gives the correct conclusion and both required proportions (18/152 ≈ 11.84% for ETFs; 19/122 ≈ 15.57% for index funds). However, it also includes a contradicted incidental claim that more ETFs than index funds track Nifty 50, even though the counts and its later correction show slightly fewer ETFs.

**Shadow probabilities**: wrong=0.205 partial=0.345 correct=0.450; expected level 1.246; truncated=true

### c087 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-ornith-1.5-9b-uncensored): Using the sector-by-year table in Exhibit 6, by how many percentage points did the Financial Services sector weight change between 1995 and March 28, 2024? Using the table's footnote, explain why this is not a comparison on an unchanged market-capitalization weighting basis.

**Reference answer**: The weight increased from 20.00% in 1995 to 33.53% in 2024, an increase of 13.53 percentage points. The footnote states that the 1995 weights use full market capitalization whereas the 2024 weights use free-float market capitalization, so the weighting basis changed.

**Candidate answer**: I have all the evidence needed from Exhibit 6 and its footnote.

## Answer

**Change: +13.53 percentage points.**

The Financial Services sector weight in Exhibit 6 was **20.00%** in 1995 and **33.53%** as of March 28, 2024 (the "2024*" column). The difference is:

33.53% − 20.00% = **+13.53 percentage points** (an increase).

**Why this is not a comparison on an unchanged market-capitalization weighting basis:**

The table's footnote states that the two endpoints use *different* weighting methodologies, so the change mixes two distinct effects rather than reflecting only real shifts in relative sector size:

- **1995 weights are based on Full (total) market capitalization.**
- **2024 weights are based on Free-Float market capitalization** ("Weights for 2024...are calculated based on Free-Float market capitalization"; the "2024*" note confirms it is as of March 28, 2024).

Because free-float weighting excludes locked-in shares from each company's weight while full-market-cap weighting includes them, comparing a Full-mcap figure to a Free-Float figure conflates genuine changes in sector composition with the mechanical difference between the two bases. The document reinforces this by noting that "weights of sectors...have changed over time due to evolving market dynamics" — and indeed the sector set itself changed (e.g., Information Technology was not represented at inception), so the comparison also spans a different universe of constituents, not just a like-for-like reweighting of the same stocks.

**Qwen rationale**: The predicted answer correctly states the 1995 weight (20.00%), the 2024 weight (33.53%), the increase of 13.53 percentage points, and the footnote-based reason that 1995 uses full market capitalization while 2024 uses free-float market capitalization. However, it adds substantive unsupported claims about the document reinforcing evolving market dynamics, the sector set changing, Information Technology not being represented at inception, and the comparison spanning a different universe of constituents. These additions are not required by the reference and are not verified.

**Shadow probabilities**: wrong=0.164 partial=0.386 correct=0.450; expected level 1.286; truncated=true

### c088 — qwen: partial, shadow: correct

**Question** (nifty-50-whitepaper-2024, derived, provider local-qwen-3.5): Using the sector-exposure table in Exhibit 4, compare Financial Services and Information Technology with their weights in the overall NSE listed-and-permitted-to-trade universe. Which is overweight and which is underweight in Nifty 50, and by how many percentage points in each case?

**Reference answer**: Financial Services is overweight: its Nifty 50 weight is 33.53% versus 27.91% in the overall universe, a difference of +5.62 percentage points. Information Technology is underweight: 13.04% versus 15.79%, a difference of -2.75 percentage points.

**Candidate answer**: Based on Exhibit 4 in the document ("Sector exposure of Nifty 50 viz-a-viz all traded equity stocks at NSE"), here are the comparisons:

**Financial Services:**
- Nifty 50 weight: **33.53%**
- Universe (all listed & permitted to trade) weight: **27.91%**
- **Overweight by 5.62 percentage points** (33.53 - 27.91 = 5.62)

**Information Technology:**
- Nifty 50 weight: **13.04%**
- Universe (all listed & permitted to trade) weight: **15.79%**
- **Underweight by 2.75 percentage points** (13.04 - 15.79 = -2.75)

**Regarding the footnote explanation:** The document does not contain a specific footnote explaining why this comparison is "not on an unchanged market-capitalization weighting basis." However, the document does state that Nifty 50 weights are based on **free-float market capitalization** (as opposed to full market capitalization), and the index is reviewed semi-annually. The universe comparison in Exhibit 4 appears to use comparable free-float methodology for both the index and the broader market, which would explain why this isn't a direct unchanged full-market-cap weighting comparison.

**Qwen rationale**: Item-based: 8/8 correct, 1 hallucinated. The predicted answer correctly states all required comparisons: Financial Services is overweight by 5.62 percentage points and Information Technology is underweight by 2.75 percentage points, with the corresponding weights. However, it adds unsupported claims about the document’s footnote absence, free-float methodology, semi-annual review, and comparable methodology for the universe, which are not verified by the reference.

**Shadow probabilities**: wrong=0.179 partial=0.373 correct=0.448; expected level 1.269; truncated=false

### c089 — qwen: correct, shadow: wrong

**Question** (Even OPD Policy Document, direct, provider local-gemma4-qat): Does the Even OPD plan have a waiting period?

**Reference answer**: No waiting period

**Candidate answer**: No, the Even OPD plan does not have a waiting period. Your Even membership starts from Day 1.

**Qwen rationale**: The predicted answer correctly states that the Even OPD plan has no waiting period. The added 'starts from Day 1' is a harmless equivalent elaboration of no waiting period and does not introduce a contradiction.

**Shadow probabilities**: wrong=0.448 partial=0.313 correct=0.238; expected level 0.790; truncated=false

### c090 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-qwen-3.5): How can a member contact Even if they have questions?

**Reference answer**: 080 4749 5555, hello@even.in, +91 - 8867900461, or text your personal Even Care team on private chat

**Candidate answer**: According to the document, members can contact Even if they have questions through the following channels:

- **Phone**: Call 080 4749 5555 or +91 - 8867900461
- **Email**: hello@even.in
- **Private chat/text**: Use the dedicated Even Care team on the Even app to text them any time you need anything for consultations, emergencies, and membership questions.

**Qwen rationale**: Item-based: 4/4 correct, 1 hallucinated. The predicted answer includes all four reference contact options, but adds unsupported claims that the chat is on the Even app and is available any time for consultations, emergencies, and membership questions.

**Shadow probabilities**: wrong=0.054 partial=0.131 correct=0.815; expected level 1.761; truncated=false

### c091 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-kimi-k3): What does the managed care benefit include according to the document?

**Reference answer**: Even doctors create your unique health profile and design specialised programs to manage your health risks and wellness goals with in-house specialists

**Candidate answer**: According to the document, the managed care benefit includes:

- **24x7 personalised healthcare** — "In sickness and in health!" Even doctors create your unique health profile and design specialised programs to improve your health and reduce the chances of hospitalisation.
- Even doctors create your unique health profile and design specialised programs to **manage your health risks and wellness goals with in-house specialists**.

**Qwen rationale**: The predicted answer includes the reference fact that doctors create a unique health profile and design specialised programs to manage health risks and wellness goals with in-house specialists. However, it adds substantive unsupported claims, such as 24x7 personalised healthcare and reducing the chances of hospitalisation.

**Shadow probabilities**: wrong=0.044 partial=0.119 correct=0.837; expected level 1.793; truncated=false

### c092 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-kimi-k3): What happens during physiotherapy if satisfactory ADL is achieved after five sessions?

**Reference answer**: Physiotherapy will stop if satisfactory ADL is achieved after the condition is reviewed following five sessions

**Candidate answer**: According to the document, during physiotherapy, your condition will be reviewed after five sessions, and **physiotherapy will stop if satisfactory ADL (Activities of Daily Living) is achieved**.

**Qwen rationale**: The predicted answer includes the essential facts: the condition is reviewed after five sessions and physiotherapy stops if satisfactory ADL is achieved. No substantive unsupported or contradictory claims are added.

**Shadow probabilities**: wrong=0.156 partial=0.348 correct=0.497; expected level 1.341; truncated=false

### c093 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, direct, provider local-qwen-3.5): What is the annual OPD cover amount under the Even membership?

**Reference answer**: ₹10 lakh a year

**Candidate answer**: The annual OPD cover amount under the Even membership is **₹10 lakh per year**.

**Qwen rationale**: The predicted answer states the annual OPD cover is ₹10 lakh per year, matching the reference answer exactly in meaning with no unsupported or contradictory claims.

**Shadow probabilities**: wrong=0.050 partial=0.095 correct=0.855; expected level 1.805; truncated=false

### c094 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-glm-5.3): What is the co-pay amount for the Even OPD plan?

**Reference answer**: ₹0 co-pay (no co-payment)

**Candidate answer**: The co-pay amount for the Even OPD plan is **₹0** (zero).

As stated in the document:

> **Co-pay: ₹0**
> Co-pay? No way. You've done your bit by paying us the subscription, we'll hold our end of the bargain.

So there is no co-pay under the Even OPD plan — members pay nothing out of pocket per service beyond their subscription.

**Qwen rationale**: The predicted answer states the essential fact that the co-pay amount is ₹0/no co-payment, matching the reference. The added explanation is consistent with the stated zero co-pay and does not introduce a substantive unsupported or contradictory claim.

**Shadow probabilities**: wrong=0.343 partial=0.300 correct=0.357; expected level 1.014; truncated=false

### c095 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, direct, provider valar-glm-5.3): What is the deductible under the Even OPD plan?

**Reference answer**: No deductible (deductible is none)

**Candidate answer**: The deductible under the Even OPD plan is **None**.

Per the document: "**Deductible: None** — The only thing we deduct from your life is stress."

This appears alongside the plan's other cost-sharing terms (Co-pay: ₹0, Waiting period: No), meaning there is no deductible amount that members must pay out of pocket before coverage kicks in.

**Qwen rationale**: The predicted answer states the essential fact that the deductible is None/no deductible. The additional wording is incidental and does not contradict the reference.

**Shadow probabilities**: wrong=0.234 partial=0.358 correct=0.408; expected level 1.174; truncated=false

### c096 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider valar-glm-5.3): What is the first step a member should follow to use Even for consultations or lab tests?

**Reference answer**: Book a quick video consultation with our in-house doctors on the Even app, by calling our support number or texting your Even Care team

**Candidate answer**: The first step is to **book a consultation with Even**.

Per the document's "How do I use Even?" section, under "For consultations and lab tests (OPD)":

**Step 1 — Book a consultation with us:** "Book a quick video consultation with our in-house doctors on the Even app, by calling your support number or texting your Even Care team. Our doctors will understand your symptoms & recommend the best course of treatment."

In other words, the member starts by booking a quick video consultation with Even's in-house doctors — via the Even app, by calling the support number, or by texting the Even Care team — so the doctors can understand their symptoms and recommend the best course of treatment.

**Qwen rationale**: The predicted answer states the essential first step: booking a quick video consultation with Even's in-house doctors via the Even app, support number, or Even Care team. The added explanation about doctors assessing symptoms is incidental and does not contradict the reference.

**Shadow probabilities**: wrong=0.040 partial=0.107 correct=0.852; expected level 1.812; truncated=false

### c097 — qwen: partial, shadow: correct

**Question** (Even OPD Policy Document, direct, provider local-gemma4-qat): What type of claims process does the Even OPD plan use?

**Reference answer**: Cashless claims process

**Candidate answer**: The Even OPD plan uses a cashless claims process. Using an Even service comes with cashless benefits, where the plan recommends facilities where you can use cashless services as per the insurer’s T&Cs.

**Qwen rationale**: The predicted answer correctly states that the Even OPD plan uses a cashless claims process, but it adds an unsupported factual claim that the plan recommends facilities where cashless services can be used.

**Shadow probabilities**: wrong=0.065 partial=0.164 correct=0.771; expected level 1.706; truncated=false

### c098 — qwen: correct, shadow: correct

**Question** (Even OPD Policy Document, rephrase, provider local-gemma4-qat): Which dental services are excluded, and what is the only dental diagnostic exception?

**Reference answer**: Consultations with a general dentist are covered. Any diagnostics or treatment related to teeth or structures supporting teeth, including examinations, cleanings, implants, fillings, crowns, extractions and surgery, are not covered. Exception: dental X-rays are covered.

**Candidate answer**: The excluded dental services include any diagnostics or treatment related to teeth or structures supporting teeth, such as examinations, cleanings, implants, fillings (where appropriate), crowns, extractions, and surgery. The only dental diagnostic exception is that dental X-rays are covered.

**Qwen rationale**: Item-based: 9/9 correct, 0 hallucinated. The predicted answer identifies the excluded dental diagnostics/treatment related to teeth or supporting structures, including examinations, cleanings, implants, fillings, crowns, extractions, and surgery, and correctly states that dental X-rays are the only diagnostic exception. The reference's note that general dentist consultations are covered is not essential to the specific question about excluded services and the diagnostic exception, and the vague 'where appropriate' qualifier does not introduce a substantive contradiction.

**Shadow probabilities**: wrong=0.139 partial=0.224 correct=0.637; expected level 1.498; truncated=false

### c099 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-qwen-3.5): According to the 'About Nifty 50 Index' text, what is the index's base date, and how is each stock's weight determined?

**Reference answer**: The base date is November 3, 1995. Each stock's weight is based on its free-float market capitalization.

**Candidate answer**: Based on the "About Nifty 50 Index" section in the document:

*   **Base Date:** The index has a base date of **November 03, 1995**.
*   **Weight Determination:** The weight of each stock in the index is based on its **free-float market capitalization**.

**Qwen rationale**: The predicted answer correctly states both essential facts: the base date is November 3, 1995, and each stock's weight is based on free-float market capitalization. No unsupported or contradictory claims are present.

**Shadow probabilities**: wrong=0.242 partial=0.343 correct=0.415; expected level 1.174; truncated=false

### c100 — qwen: correct, shadow: correct

**Question** (nifty-50-whitepaper-2024, direct, provider local-gemma4-qat): According to the 'International Presence – ETFs & Index Funds' text, how many international ETFs and international index funds were based on Nifty 50 as of March 28, 2024, and what was the total AUM of each group?

**Reference answer**: There were 9 international ETFs with total AUM of USD 2,266 million and 6 international index funds with total AUM of USD 855 million.

**Candidate answer**: As of March 28, 2024, there are 9 international ETFs based on Nifty 50 with a total AUM of USD 2,266 Mn, and 6 international index funds with a total AUM of USD 855 Mn.

**Qwen rationale**: Item-based: 4/4 correct, 0 hallucinated. The predicted answer matches all essential facts: 9 international ETFs with total AUM of USD 2,266 million, and 6 international index funds with total AUM of USD 855 million. No unsupported or contradictory claims are present.

**Shadow probabilities**: wrong=0.070 partial=0.158 correct=0.771; expected level 1.701; truncated=false

