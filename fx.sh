#!/bin/bash
# $1=url $2=outfile $3=provider
./mcp2.sh omniroute_web_fetch "{\"url\":\"$1\",\"format\":\"markdown\",\"provider\":\"${3:-firecrawl}\"}" > "$2.raw"
python -I -X utf8 - "$2" <<'PY'
import json, sys, re
p = sys.argv[1]
raw = open(p + '.raw', encoding='utf-8', errors='replace').read().strip()
if raw.startswith('data: '): raw = raw[6:]
o = json.loads(raw)
txt = o['result']['content'][0]['text']
try: c = json.loads(txt).get('content') or ''
except Exception: c = txt
def han(s): return sum(1 for ch in s if '\u4e00' <= ch <= '\u9fff')
try:
    m = c.encode('gbk','ignore').decode('utf-8','ignore')
    if han(c) < 20 < han(m): c = m
except Exception: pass
open(p,'w',encoding='utf-8').write(c)
print(p, 'chars', len(c), 'han', han(c))
print(c[:300].replace('\n',' '))
PY
