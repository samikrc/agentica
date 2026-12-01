"""Convert Julia-1.5's vendor fixture (runtime/tests/fixtures/reference.json)
into the JVM test resource format.

The vendor file is the independent correctness reference: rows and expected
logits produced by the vendor, not by us. Dict states are pre-rendered with
the reference runtime's exact rule — json.dumps(state, ensure_ascii=False) —
because the JVM has no Python-exact JSON renderer.

Usage: python convert_vendor_reference.py <vendor-reference.json> <output.json>
"""
import json
import sys


def main():
    src, out = sys.argv[1], sys.argv[2]
    data = json.load(open(src))
    logits = data['logits']['julia-1.5/core']
    fixtures = []
    for i, (row, expected) in enumerate(zip(data['rows'], logits)):
        state = row['state']
        state_text = state if isinstance(state, str) else json.dumps(state, ensure_ascii=False)
        fixtures.append({
            'name': f'vendor-{i}-{row["type"]}',
            'stateText': state_text,
            'question': row['question'],
            'type': row['type'],
            'options': row['options'],
            'logits': expected,
        })
    json.dump({'format': 1, 'source': 'SupersonicLabs/Julia-1.5 runtime/tests/fixtures/reference.json', 'fixtures': fixtures}, open(out, 'w'), indent=1)
    print(f'{len(fixtures)} vendor rows -> {out}')


if __name__ == '__main__':
    main()
