"""Extract a fixed gold-labeled sample from decima's vendor bench suites.

Produces the JVM test resource `vendor-decima-bench.json` from the vendor's
own benchmark registry (public datasets with gold labels: agnews, xnli, sst5).
Requires the decima package copy and bench/datasets.py on sys.path — see the
paths below — plus the `datasets` pip package.

Usage: python extract_decima_bench.py <output.json>
"""
import json
import sys

sys.path.insert(0, '/tmp/decima-bench')
sys.path.insert(0, '/home/samik/.local/share/Agentica/models/decima-pkg')

from bench.datasets import REGISTRY

LIMIT = 25
SUITES = ['agnews/en', 'xnli/en', 'sst5/en']

out = []
for key in SUITES:
    task = REGISTRY[key](LIMIT, 0)
    q = task.question
    for i, (state, gold) in enumerate(zip(task.states, task.gold)):
        out.append({
            'id': f'{key}/{i}',
            'suite': key,
            'kind': q.kind,
            'question': q.text,
            'choices': list(q.choices),
            'state': state,
            'gold': gold,
        })
    print(f'{key}: {len(task.states)} items, {len(q.choices)} choices, kind={q.kind}')

json.dump({'format': 1, 'source': 'amyrmahdy/decima bench (REGISTRY, SEED=0, eval slice)', 'items': out},
          open(sys.argv[1], 'w'), indent=1)
print(f'{len(out)} items total')
