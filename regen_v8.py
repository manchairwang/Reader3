# -*- coding: utf-8 -*-
import json, re, sqlite3, io, sys, time, html
sys.stdout.reconfigure(encoding='utf-8', errors='replace')

s = open('cache_v8.xml', encoding='utf-8', errors='replace').read()
tk_maps = {k: html.unescape(v) for k, v in
           re.findall(r'<string name="(tk_-?\d+)">([^<]*)</string>', s)}

def jhash(u):
    h = 0
    for c in u: h = (31 * h + ord(c)) & 0xFFFFFFFF
    return h - (1 << 32) if h >= 1 << 31 else h

def dec_arrays(t):
    d = json.JSONDecoder(); out = []; i = 0
    while i < len(t):
        while i < len(t) and t[i] not in '[{': i += 1
        if i >= len(t): break
        try: o, e = d.raw_decode(t, i)
        except Exception: break
        i = e
        if isinstance(o, list): out.extend(o)
    return out

db = sqlite3.connect('D:/Prj/ReaderWithPic/explore_test/legado_v8.db')
cols = [r[1] for r in db.execute("PRAGMA table_info(book_sources)")]
rows = db.execute("select * from book_sources where enabledExplore=1 or (exploreUrl is not null and exploreUrl != '')").fetchall()
now = int(time.time() * 1000)
out = []; stripped = 0; tagged = 0; deadmark = 0
for row in rows:
    r = dict(zip(cols, row))
    for b in ('enabled', 'enabledExplore', 'enabledCookieJar'):
        if b in r and r[b] is not None: r[b] = bool(r[b])
    for col in ('ruleSearch','ruleExplore','ruleBookInfo','ruleToc','ruleContent','ruleReview'):
        v = r.pop(col, None)
        if v:
            try: r[col] = json.loads(v)
            except Exception: r[col] = v

    m = {}
    tm = tk_maps.get('tk_%d' % jhash(r['bookSourceUrl']))
    if tm:
        try: m = json.loads(tm)
        except Exception: m = {}
    dead_keys = {k for k, v in m.items() if v == '-'}
    deadmark += len(dead_keys)

    # 静态栏目能直接删掉死栏目, @js 栏目交给 App 按标题过滤
    eu = r.get('exploreUrl') or ''
    if isinstance(eu, str) and eu.strip().startswith('[') and dead_keys:
        kinds = [k for k in dec_arrays(eu) if isinstance(k, dict) and k.get('url')]
        alive = [k for i, k in enumerate(kinds)
                 if ('%s#%d' % (k.get('title') or '', i)) not in dead_keys]
        if kinds and not alive:
            r['exploreUrl'] = ''
        elif len(alive) != len(kinds):
            r['exploreUrl'] = json.dumps(alive, ensure_ascii=False)
            stripped += len(kinds) - len(alive)

    if m:
        r['exploreKindChars'] = json.dumps(m, ensure_ascii=False); tagged += 1
    else:
        r.pop('exploreKindChars', None)
    r['lastUpdateTime'] = now
    out.append(r)

OUT = r'W:/Others/Incoming/PRJ/Reader3pic/shareBookSource.json'
with io.open(OUT, 'w', encoding='utf-8') as f:
    json.dump(out, f, ensure_ascii=False)
print('源', len(out), '| 静态删死栏目', stripped, '| 死标记总数', deadmark,
      '| 带实测维度表', tagged, '| 大小%.1fMB' % (len(open(OUT,'rb').read())/1048576))
