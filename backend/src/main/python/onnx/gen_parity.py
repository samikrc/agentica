"""Generate parity fixtures for validating the Java/ONNX decision pipeline.

For each fixture row this records the reference serialization (token ids, marker
positions, qtype, truncation flag) produced by the canonical ``julia15`` encoder,
plus the logits produced by the traceable ``julia`` PyTorch module that the ONNX
graph is exported from. The Java parity test must reproduce ids/markers/qtype
exactly and match logits within fp tolerance.

Run with: python gen_parity.py <checkpoint-dir> <output.json>
Requires: torch, transformers, safetensors, tokenizers.
"""
import json
import sys
from pathlib import Path

import torch
from tokenizers import Tokenizer


def cases():
    return [
        {
            'name': 'choice_three_way_routing',
            'row': {'state': 'Customer: I was charged twice for my order #8812 and want my money back.',
                    'question': 'Which team should handle this request?',
                    'type': 'choice',
                    'options': ['Billing and refunds', 'Technical support', 'Sales inquiries']},
        },
        {
            'name': 'choice_two_options',
            'row': {'state': 'The retrieval round returned 3 chunks but none mention the requested config key.',
                    'question': 'Is the evidence sufficient to answer?',
                    'type': 'choice',
                    'options': ['Sufficient evidence, answer now', 'Insufficient, search again']},
        },
        {
            'name': 'choice_unicode',
            'row': {'state': 'Usuário: fui cobrado duas vezes pelo pedido nº 42. العميل غاضب.',
                    'question': 'Qual equipe deve tratar deste pedido?',
                    'type': 'choice',
                    'options': ['Cobrança', 'Suporte técnico', 'Vendas', 'Fraude', 'Outro']},
        },
        {
            'name': 'choice_eight_options',
            'row': {'state': 'Agent run finished: 12 iterations, 4 search rounds, final answer cites 2 sources.',
                    'question': 'Did the agent complete the task successfully?',
                    'type': 'choice',
                    'options': ['yes', 'no', 'partially', 'unclear', 'yes with caveats', 'no but close',
                                'cannot determine', 'needs review']},
        },
        {
            'name': 'noul_refund',
            'row': {'state': 'Customer: my card was charged twice this month for the same subscription.',
                    'question': 'Should we refund the duplicate charge?',
                    'type': 'noul',
                    'options': ['No refund is warranted', 'A refund is warranted']},
        },
        {
            'name': 'noul_json_state',
            'row': {'state': {'player_hp': 2, 'boss_hp': 50, 'potions': 1},
                    'question': 'Is the player about to die?',
                    'type': 'noul',
                    'options': ['false', 'true']},
        },
        {
            'name': 'score_three_levels',
            'row': {'state': 'The answer addresses the question but cites no evidence and one claim is unsupported.',
                    'question': 'Rate the answer quality',
                    'type': 'score',
                    'options': ['poor', 'acceptable', 'excellent']},
        },
        {
            'name': 'score_five_levels',
            'row': {'state': 'The summary covers all key points, is well structured, and every claim is cited.',
                    'question': 'Rate completeness',
                    'type': 'score',
                    'options': ['very low', 'low', 'medium', 'high', 'very high']},
        },
        {
            'name': 'truncated_long_state',
            'row': {'state': 'word ' * 1500,
                    'question': 'Is there any content here?',
                    'type': 'choice',
                    'options': ['yes', 'no']},
        },
        {
            'name': 'special_characters',
            'row': {'state': 'Error: "unexpected token" at line 42\n\tpath: /tmp/a b/c\\d.txt <xml>&amp; entities',
                    'question': 'What kind of error is this?',
                    'type': 'choice',
                    'options': ['parse error', 'filesystem error', 'network error']},
        },
        {
            'name': 'empty_state',
            'row': {'state': '',
                    'question': 'Is there any information available?',
                    'type': 'choice',
                    'options': ['yes', 'no']},
        },
        {
            'name': 'long_option_text',
            'row': {'state': 'The deployment failed during the database migration step.',
                    'question': 'What should the on-call engineer do first?',
                    'type': 'choice',
                    'options': [
                        'Roll back the migration immediately using the documented rollback procedure for the current release train',
                        'retry']},
        },
    ]


def main():
    checkpoint = Path(sys.argv[1]).resolve()
    output = Path(sys.argv[2])
    sys.path.insert(0, str(checkpoint))
    sys.path.insert(0, str(checkpoint / 'runtime'))

    from julia15.encoding import Encoder
    from julia.model import JuliaDecisionModel

    tokenizer = Tokenizer.from_file(str(checkpoint / 'tokenizer/tokenizer.json'))
    encoder = Encoder(tokenizer, max_length=1024, head_length=512)
    model = JuliaDecisionModel.from_pretrained(checkpoint, memory_map=True)
    model.eval()

    fixtures = []
    for case in cases():
        encoded = encoder.encode(case['row'])
        ids = encoded['ids']
        markers = encoded['markers']
        length = len(ids)
        with torch.no_grad():
            logits = model(
                torch.tensor([ids], dtype=torch.long),
                torch.ones((1, length), dtype=torch.long),
                torch.tensor([markers], dtype=torch.long),
                torch.ones((1, len(markers)), dtype=torch.bool),
                torch.tensor([encoded['qtype']], dtype=torch.long),
            )[0]
            # the vendor runtime divides by the learned per-qtype temperature
            logits = (logits / model.temperature[encoded['qtype']]).tolist()
        from julia15.encoding import render_state
        fixtures.append({
            'name': case['name'],
            'row': case['row'],
            'stateText': render_state(case['row']['state']),
            'ids': ids,
            'markers': markers,
            'qtype': encoded['qtype'],
            'truncated': encoded['truncated'],
            'logits': logits,
        })
        print(f"{case['name']}: len={length} markers={len(markers)} truncated={encoded['truncated']} "
              f"logits={[round(x, 3) for x in logits]}")

    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps({'format': 1, 'fixtures': fixtures}, indent=1))
    print(output)


if __name__ == '__main__':
    main()
