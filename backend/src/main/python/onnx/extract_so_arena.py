"""Extract SO-Arena static decision items into the Agentica bake-off corpus format.

Reads `inputs.jsonl` and `answers.jsonl` from the extracted SO-Arena data archive
(so-arena-data-v1.0-paper.tar.gz, pinned revision 73993a4e — see data-lock.json in
the SO-Arena repository) and writes a corpus JSON in the same schema as
`src/test/resources/decisionModel/corpus.json`:
{name, family, kind, state, question, options, expected}.

Coverage and filtering rules (agreed scope):
- Domains: Intent & Routing, Retrieval & Reranking, Task Completion Verification,
  Sentiment & Emotion Understanding. All other domains are skipped.
- Items with more than 20 options are dropped: the DecisionRequest contract is
  2-20 options, and Julia was trained with at most 20.
- Intent medium/hard rows are multi-label noul batteries; each row contributes at
  most two component cases (first positive, first negative in component order) to
  keep the corpus balanced and bounded. Gold per component is exact membership of
  the component's native label in the row's target list (verified: positive count
  equals target length for every row in both tiers).
- Verification rows whose state is numeric robot observations (robot_obs) are
  skipped: they are not meaningful inputs for text decision models.
- Sentiment contributes the first 25 score rows and first 25 choice rows in file
  order (the literal first 50 rows are all score-type Amazon star items, which
  would skew the sample to a single task).

Noul rendering: options are generic polarity descriptions with false first, matching
the corpus contract (position 0 = false, position 1 = true).

The fixture is written outside git (model/data dir) because states repeat across
component cases and the full file is multi-MB; this script is the committed,
deterministic generator.

Usage: python extract_so_arena.py <so-arena-data-dir> <output.json>
"""
import json
import re
import sys
from collections import Counter

NOUL_OPTIONS = ["The statement is false", "The statement is true"]
PAT_HARD = re.compile(r'Native intent key \(verbatim\): (\S+)')
PAT_MED = re.compile(r'intent label "([^"]+)"')

INTENT = 'Intent & Routing'
RETRIEVAL = 'Retrieval & Reranking'
VERIFICATION = 'Task Completion Verification'
SENTIMENT = 'Sentiment & Emotion Understanding'


def load(dirpath):
    inputs = {}
    for line in open(f'{dirpath}/inputs.jsonl'):
        r = json.loads(line)
        inputs[r['id']] = r
    answers = {}
    for line in open(f'{dirpath}/answers.jsonl'):
        r = json.loads(line)
        answers[r['id']] = r
    return inputs, answers


def state_text(state):
    """Renders a state as text: strings pass through, objects serialize as compact JSON."""
    return state if isinstance(state, str) else json.dumps(state, separators=(',', ':'))


def one_hot_index(target):
    """Returns the index of the single 1.0 in a one-hot target vector, or None."""
    if not isinstance(target, list):
        return None
    hits = [i for i, v in enumerate(target) if v >= 0.5]
    return hits[0] if len(hits) == 1 else None


def extract(inputs, answers):
    cases = []
    stats = Counter()

    def emit(row_id, family, kind, state, question, options, expected):
        if not (2 <= len(options) <= 20):
            stats[f'{family}/dropped-option-count'] += 1
            return
        if expected is None or not (0 <= expected < len(options)):
            stats[f'{family}/dropped-bad-gold'] += 1
            return
        cases.append({
            'name': row_id, 'family': family, 'kind': kind,
            'state': state_text(state), 'question': question,
            'options': options, 'expected': expected,
        })
        stats[f'{family}/kept'] += 1

    rows = sorted(inputs.items())
    for row_id, row in rows:
        dom = row['domain']
        diff = row.get('difficulty') or 'all'
        inp = row['input']
        ans = answers.get(row_id)
        if ans is None:
            stats[f'{dom}/dropped-no-answer'] += 1
            continue

        if dom == INTENT and diff == 'easy':
            # single question per row: choice with criteria dict, or plain noul
            q = list(inp['questions'].values())[0]
            if q['type'] == 'choice':
                keys = list(q['criteria'].keys())
                options = [q['criteria'][k] for k in keys]
                expected = keys.index(ans['target']) if ans['target'] in keys else None
                emit(row_id, 'so-arena/intent/easy', 'choice', inp['state'], q['instructions'], options, expected)
            elif q['type'] == 'noul':
                expected = 1 if ans['target'] is True else 0
                emit(row_id, 'so-arena/intent/easy', 'noul', inp['state'], q['instructions'], NOUL_OPTIONS, expected)

        elif dom == INTENT and diff in ('medium', 'hard'):
            # multi-label noul battery: at most first-positive + first-negative per row
            pat = PAT_MED if diff == 'medium' else PAT_HARD
            target = set(ans['target'])
            pos = neg = None
            for comp, q in inp['questions'].items():
                m = pat.search(q['instructions'])
                if not m:
                    stats[f'so-arena/intent/{diff}/dropped-parse'] += 1
                    continue
                gold = m.group(1) in target
                if gold and pos is None:
                    pos = (comp, q, 1)
                elif not gold and neg is None:
                    neg = (comp, q, 0)
                if pos and neg:
                    break
            for picked in (pos, neg):
                if picked is None:
                    continue
                comp, q, expected = picked
                emit(f'{row_id}/{comp}', f'so-arena/intent/{diff}', 'noul',
                     inp['state'], q['instructions'], NOUL_OPTIONS, expected)

        elif dom == RETRIEVAL:
            q = list(inp['questions'].values())[0]
            family = f'so-arena/retrieval/{diff}'
            if q['type'] == 'noul':
                expected = 1 if ans['target'] is True else 0
                emit(row_id, family, 'noul', inp['state'], q['instructions'], NOUL_OPTIONS, expected)
            elif q['type'] == 'score':
                options = list(q['criteria'])
                expected = ans['target'] if isinstance(ans['target'], int) else None
                emit(row_id, family, 'score', inp['state'], q['instructions'], options, expected)

        elif dom == VERIFICATION:
            if 'robot_obs' in json.dumps(inp['state'])[:2000]:
                stats[f'so-arena/verification/{diff}/dropped-numeric-state'] += 1
                continue
            family = f'so-arena/verification/{diff}'
            gold = one_hot_index(ans['target'])
            if inp['type'] == 'noul':
                keys = [o['key'] for o in inp['options']]
                descs = {o['key']: o['desc'] for o in inp['options']}
                if sorted(keys) != ['no', 'yes']:
                    stats[f'{family}/dropped-noul-keys'] += 1
                    continue
                # remap to false-first: position 0 = no, 1 = yes
                expected = None
                if gold is not None:
                    expected = 0 if keys[gold] == 'no' else 1
                emit(row_id, family, 'noul', inp['state'], inp['question'],
                     [descs['no'], descs['yes']], expected)
            else:
                options = [o['desc'] for o in inp['options']]
                emit(row_id, family, inp['type'], inp['state'], inp['question'], options, gold)

    # sentiment: first 25 score + first 25 choice rows in file order that fit the
    # 20-option contract (the first choice rows are 28-label GoEmotions items)
    srows = [(i, r) for i, r in rows if r['domain'] == SENTIMENT]
    picked = {'score': [], 'choice': []}
    for row_id, row in srows:
        t = row['input'].get('type')
        if t in picked and len(picked[t]) < 25 and len(row['input']['options']) <= 20:
            picked[t].append((row_id, row))
    for t, group in picked.items():
        for row_id, row in group:
            inp = row['input']
            gold = one_hot_index(answers[row_id]['target'])
            options = [o['desc'] for o in inp['options']]
            emit(row_id, 'so-arena/sentiment', t, inp['state'], inp['question'], options, gold)

    return cases, stats


def main():
    data_dir, out_path = sys.argv[1], sys.argv[2]
    inputs, answers = load(data_dir)
    cases, stats = extract(inputs, answers)
    json.dump({
        'format': 1,
        'source': 'SO-Arena v1.0-paper (inputs.jsonl + answers.jsonl, pinned revision 73993a4e)',
        'cases': cases,
    }, open(out_path, 'w'), indent=1)
    total_kept = sum(v for k, v in stats.items() if k.endswith('/kept'))
    print(f'{len(cases)} cases written to {out_path}')
    for key in sorted(stats):
        print(f'  {key}: {stats[key]}')


if __name__ == '__main__':
    main()
