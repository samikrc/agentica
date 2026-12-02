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

KIND_MAP = {'choose': 'choice', 'verify': 'noul', 'score': 'score'}

out = []
for key in SUITES:
    task = REGISTRY[key](LIMIT, 0)
    q = task.question
    for i, (state, gold) in enumerate(zip(task.states, task.gold)):
        out.append({
            'name': f'{key}/{i}',
            'family': f'decima-bench/{key}',
            'kind': KIND_MAP[q.kind],
            'state': state,
            'question': q.text,
            'options': list(q.choices),
            'expected': gold,
        })
    print(f'{key}: {len(task.states)} items, {len(q.choices)} choices, kind={q.kind}')

json.dump({'format': 1, 'source': 'amyrmahdy/decima bench (REGISTRY, SEED=0, eval slice) — corpus schema', 'cases': out},
          open(sys.argv[1], 'w'), indent=1)
print(f'{len(out)} cases total')
