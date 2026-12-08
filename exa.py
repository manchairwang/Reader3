# -*- coding: utf-8 -*-
import json, re, sys
def load(path):
    raw = open(path, encoding='utf-8', errors='replace').read()
    if raw.startswith('data: '): raw = raw[6:]
    outer = json.loads(raw)
    txt = outer['result']['content'][0]['text']
    try:
        o = json.loads(txt)
        if isinstance(o, dict) and 'results' in o: return o['results']
    except Exception:
        pass
    return [{'title': '', 'snippet': txt}]
if __name__ == '__main__':
    for f in sys.argv[1:]:
        for r in load(f):
            print('###', (r.get('title') or '')[:80], '|', r.get('url',''))
            print((r.get('snippet') or '')[:800].replace('\n',' '))
            print()
