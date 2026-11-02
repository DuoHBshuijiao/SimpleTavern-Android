"""Makes a copy of a desktop export ZIP with every credential removed, the only form of test data allowed on the phone.

Blanks every JSON field whose name says it holds a secret (apiKey, api_key, token, secret, password, ...), then
checks every entry of the result for the removed values and for key-shaped strings (sk-..., AIza...). Any hit
fails the run and no output is kept. Never prints a value.

Usage: python -I strip-keys.py <in.zip> <out.zip>
"""
import json
import re
import sys
import zipfile

SECRET_NAME = re.compile(r'(api_?key|access_?key|secret|password|passwd|token|credential|authorization|bearer)', re.I)
# Names that match the pattern above but hold no secret.
NOT_SECRET = {'cacheKey', 'tokenizer', 'maxTokens', 'max_tokens', 'tokens', 'tokenCount', 'token_count',
              'contextTokens', 'promptTokens', 'completionTokens', 'totalTokens', 'reasoningTokens', 'cachedTokens'}
KEY_SHAPED = [re.compile(p) for p in (rb'sk-[A-Za-z0-9_-]{16,}', rb'AIza[0-9A-Za-z_-]{30,}', rb'xai-[A-Za-z0-9]{20,}',
                                      rb'gsk_[A-Za-z0-9]{20,}', rb'eyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{20,}')]


def strip(node, removed, path=''):
    if isinstance(node, dict):
        for k, v in list(node.items()):
            if isinstance(v, str) and v and SECRET_NAME.search(k) and k not in NOT_SECRET and not k.endswith(('Id', '_id', 'Count', 'Limit', 'Tokens')):
                removed.append((path + '/' + k, v))
                node[k] = ''
            else:
                strip(v, removed, path + '/' + k)
    elif isinstance(node, list):
        for i, v in enumerate(node):
            strip(v, removed, f'{path}[{i}]')


def main(src, dst):
    removed = []
    entries = []
    with zipfile.ZipFile(src) as z:
        for info in z.infolist():
            data = z.read(info)
            if info.filename.endswith('.json'):
                try:
                    doc = json.loads(data.decode('utf-8'))
                except (UnicodeDecodeError, json.JSONDecodeError):
                    doc = None
                if doc is not None:
                    before = len(removed)
                    strip(doc, removed, info.filename)
                    if len(removed) != before:
                        data = json.dumps(doc, ensure_ascii=False, indent=2).encode('utf-8')
            entries.append((info, data))
    secrets = {v.encode('utf-8') for _, v in removed if len(v) >= 8}
    problems = []
    for info, data in entries:
        if any(s in data for s in secrets):
            problems.append(f'{info.filename}: a removed value still appears')
        for p in KEY_SHAPED:
            if p.search(data):
                problems.append(f'{info.filename}: key-shaped string matching {p.pattern[:8]!r}')
    if problems:
        print('refusing to write output:', *problems, sep='\n  ')
        sys.exit(1)
    with zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED) as out:
        for info, data in entries:
            out.writestr(info, data)
    print(f'{len(entries)} entries, {len(removed)} secret fields blanked:')
    for field, _ in removed:
        print('  ' + field)
    print(f'no secrets left; wrote {dst}')


if __name__ == '__main__':
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
