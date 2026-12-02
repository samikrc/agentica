"""Generate parity fixtures for the Java decima pipeline.

Runs the reference DecimaOnnx Python runtime (torch-free) on fixture rows and
records rendered state/choice texts plus per-option probabilities. The Java
parity test compares its own probabilities against these references.

Run with: python gen_parity_decima.py <decima-pkg-dir> <export-dir> <output.json>
Requires: onnxruntime, transformers, numpy (no torch needed by decima/runtime.py).
"""
import json
import sys
from pathlib import Path

import numpy as np


def cases():
    return [
        {
            'name': 'choose_routing',
            'state': 'My card was charged twice for order #8812 and I want my money back.',
            'kind': 'choose',
            'question': 'Which team should handle this request?',
            'choices': ['Billing and refunds', 'Technical support', 'Sales inquiries'],
        },
        {
            'name': 'verify_refund',
            'state': 'Customer: my card was charged twice this month for the same subscription.',
            'kind': 'verify',
            'question': 'Should we refund the duplicate charge?',
            'choices': ['No refund is warranted', 'A refund is warranted'],
        },
        {
            'name': 'verify_evidence',
            'state': 'The retrieval round returned 3 chunks but none mention the requested config key.',
            'kind': 'verify',
            'question': 'Is the evidence sufficient to answer the user?',
            'choices': ['Insufficient evidence, search again', 'Sufficient evidence, answer now'],
        },
        {
            'name': 'choose_unicode',
            'state': 'Usuário: fui cobrado duas vezes pelo pedido nº 42.',
            'kind': 'choose',
            'question': 'Qual equipe deve tratar deste pedido?',
            'choices': ['Cobrança', 'Suporte técnico', 'Vendas', 'Fraude'],
        },
        {
            'name': 'score_three_levels',
            'state': 'The answer addresses the question but cites no evidence and one claim is unsupported.',
            'kind': 'score',
            'question': 'Rate the answer quality',
            'choices': ['poor', 'acceptable', 'excellent'],
        },
        {
            'name': 'score_five_levels',
            'state': 'The summary covers all key points, is well structured, and every claim is cited.',
            'kind': 'score',
            'question': 'Rate completeness',
            'choices': ['very low', 'low', 'medium', 'high', 'very high'],
        },
        {
            'name': 'choose_eight_options',
            'state': 'Agent run finished: 12 iterations, 4 search rounds, final answer cites 2 sources.',
            'kind': 'choose',
            'question': 'Did the agent complete the task successfully?',
            'choices': ['yes', 'no', 'partially', 'unclear', 'yes with caveats', 'no but close',
                        'cannot determine', 'needs review'],
        },
        {
            'name': 'truncated_long_state',
            'state': 'word ' * 1500,
            'kind': 'choose',
            'question': 'Is there any content here?',
            'choices': ['yes', 'no'],
        },
        {
            'name': 'empty_state',
            'state': '',
            'kind': 'choose',
            'question': 'Is there any information available?',
            'choices': ['yes', 'no'],
        },
        {
            'name': 'special_characters',
            'state': 'Error: "unexpected token" at line 42\n\tpath: /tmp/a b/c\\d.txt <xml>&amp; entities',
            'kind': 'choose',
            'question': 'What kind of error is this?',
            'choices': ['parse error', 'filesystem error', 'network error'],
        },
    ]


def main():
    pkg_dir, export_dir, output = sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3])
    sys.path.insert(0, pkg_dir)

    from decima.runtime import DecimaOnnx
    from decima.types import Question

    rt = DecimaOnnx(export_dir, threads=1)

    fixtures = []
    for case in cases():
        q = Question(case['question'], case['choices'], kind=case['kind'])
        log_probs = rt.decide_logits(case['state'], q)
        probs = np.exp(log_probs).tolist()
        state_text = rt._state(case['state'], q)
        key, qt = rt._choice_key(q)
        choice_texts = rt._choice_texts(q, qt)
        fixtures.append({
            'name': case['name'],
            'state': case['state'],
            'question': case['question'],
            'kind': case['kind'],
            'choices': case['choices'],
            'stateText': state_text,
            'choiceTexts': choice_texts,
            'probabilities': probs,
        })
        print(f"{case['name']}: probs={[round(x, 3) for x in probs]}")

    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps({'format': 1, 'fixtures': fixtures}, indent=1))
    print(output)


if __name__ == '__main__':
    main()
