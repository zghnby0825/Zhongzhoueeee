#!/usr/bin/env python3
# SPDX-License-Identifier: LGPL-2.1-or-later
"""Reproduce stroke-filter.tsv offline from pinned, attributed source data."""
import argparse
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
PINS = {
    'stroke.dict.yaml': 'b3e93dce89c185f45c3d6e189b86b3a8626913352cc85e1094c786579a665791',
    'stroke-order.tsv': 'db5dc514cae95723884e4041f722384ac695399dc8230daf7c3a713c9f9a166c',
}
KEYS = frozenset('hspnz')
SHAPES = {name: key for key, names in {
    'h': 'H T', 's': 'S SG', 'p': 'P', 'n': 'D N',
    'z': 'HZ HP HG HZG HZT HZW HZZ HXG HZWG HPWG HZZP HZZZG HZZZ SZ SW ST SZP SZZ SWG SZWG PZ PD WG XG BXG',
}.items() for name in names.split()}


def validate(character, sequence):
    if len(character) != 1 or 0xD800 <= ord(character) <= 0xDFFF:
        raise ValueError(f'not a Unicode scalar: {character!r}')
    if not sequence or not set(sequence) <= KEYS:
        raise ValueError(f'invalid stroke sequence for {character!r}')


def parse_rime(text):
    result = {}
    body = False
    for number, line in enumerate(text.splitlines(), 1):
        if line.strip() == '...':
            body = True
            continue
        if not body or not line.strip() or line.startswith('#'):
            continue
        fields = line.split('\t')
        if len(fields) < 2:
            raise ValueError(f'rime line {number}: missing tab')
        char, seq = fields[:2]
        validate(char, seq)
        result.setdefault(char, set()).add(seq)
    if not body or not result:
        raise ValueError('missing Rime data body')
    return result


def parse_mainland(text):
    result = {}
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.startswith('#'):
            continue
        fields = line.split('\t')
        if len(fields) < 2:
            raise ValueError(f'mainland line {number}: missing tab')
        char, shapes = fields[:2]
        try:
            seq = ''.join(SHAPES[shape] for shape in shapes.split())
        except KeyError as exc:
            raise ValueError(f'mainland line {number}: unknown shape {exc}') from exc
        validate(char, seq)
        if char in result:
            raise ValueError(f'duplicate mainland character {char}')
        result[char] = {seq}
    if not result:
        raise ValueError('empty mainland data')
    return result


def merge(fallback, mainland):
    # Match Youmo: authoritative mainland order wins; variants only where it has no entry.
    result = {char: set(seqs) for char, seqs in fallback.items()}
    result.update({char: set(seqs) for char, seqs in mainland.items()})
    return result


def encode(table):
    return ''.join(f'{char}\t{seq}\n' for char in sorted(table, key=ord)
                   for seq in sorted(table[char])).encode('utf-8')


def generate():
    texts = {}
    for name, expected in PINS.items():
        data = (HERE / 'sources' / name).read_bytes()
        if hashlib.sha256(data).hexdigest() != expected:
            raise ValueError(f'source hash mismatch: {name}')
        texts[name] = data.decode('utf-8')
    fallback = parse_rime(texts['stroke.dict.yaml'])
    mainland = parse_mainland(texts['stroke-order.tsv'])
    table = merge(fallback, mainland)
    data = encode(table)
    return data, {
        'characters': len(table), 'entries': sum(map(len, table.values())),
        'mainland_characters': len(mainland),
        'supplementary_characters': sum(ord(char) > 0xFFFF for char in table),
        'sha256': hashlib.sha256(data).hexdigest(), 'source_sha256': PINS,
        'rime_stroke_commit': '1e8fff9b9494ddec23b0cbc526bcfd8171a6fd48',
        'youmo_commit': '8f78e8f3ef84f343c40c4d9bde8449a5a75123d8',
        'policy': 'mainland-first; fallback variants; first Unicode scalar; prefix',
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    data, metadata = generate()
    dest = ROOT / 'native/rime-data/stroke-filter.tsv'
    manifest = HERE / 'manifest.json'
    text = json.dumps(metadata, ensure_ascii=False, indent=2) + '\n'
    if args.check:
        if dest.read_bytes() != data or manifest.read_text(encoding='utf-8') != text:
            raise SystemExit('generated data/manifest differs')
    else:
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
        manifest.write_text(text, encoding='utf-8')
    print(json.dumps(metadata, ensure_ascii=False))


if __name__ == '__main__':
    main()
