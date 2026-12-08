# -*- coding: utf-8 -*-
import json, re, sqlite3, io, sys, time, html
sys.stdout.reconfigure(encoding='utf-8', errors='replace')
s = open('cache_final.xml', encoding='utf-8', errors='replace').read()
k_chars = dict(re.findall(r'<string name="(k_-?\d+)">([^<]*)</string>', s))
tk_maps = {}
for k, v in re.findall(r'<string name="(tk_-?\d+)">([^<]*)</string>', s):
    tk_maps[k] = html.unescape(v)
dead = set(re.findall(r'<boolean name="(d_-?\d+)" value="true"', s))
dead |= {'x_' + m for m, v in re.findall(r'<int name="(x_-?\d+)" value="(\d+)"', s) if int(v) >= 2}

def jhash(u):
    h = 0
    for c in u:
        h = (31 * h + ord(c)) & 0xFFFFFFFF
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

db = sqlite3.connect('D:/Prj/ReaderWithPic/explore_test/legado_v6.db')
cols = [r[1] for r in db.execute("PRAGMA table_info(book_sources)")]
rows = db.execute("select * from book_sources where enabledExplore=1 or exploreUrl != ''").fetchall()
now = int(time.time() * 1000)
out = []; dk = 0; ds = 0; tagged = 0
for row in rows:
    r = dict(zip(cols, row))
    for b in ('enabled', 'enabledExplore', 'enabledCookieJar'):
        if b in r and r[b] is not None: r[b] = bool(r[b])
    for col in ('ruleSearch','ruleExplore','ruleBookInfo','ruleToc','ruleContent','ruleReview'):
        v = r.pop(col, None)
        if v:
            try: r[col] = json.loads(v)
            except Exception: r[col] = v
    eu = r.get('exploreUrl') or ''
    # 1) 静态可解析的栏目: 剔除死栏目
    if isinstance(eu, str) and eu.strip().startswith('['):
        kinds = [k for k in dec_arrays(eu) if isinstance(k, dict) and k.get('url')]
        alive = []
        for k in kinds:
            if ('d_%d' % jhash(k['url'])) in dead or ('x_%d' % jhash(k['url'])) in dead: dk += 1
            else: alive.append(k)
        if kinds and not alive:
            r['exploreUrl'] = ''; ds += 1
        elif len(alive) != len(kinds):
            r['exploreUrl'] = json.dumps(alive, ensure_ascii=False)
    elif isinstance(eu, str) and eu.strip() and not eu.strip().startswith(('<js>', '@js:', '[')):
        keep = []
        for p in re.split(r'(?:&&|\n)', eu):
            st = p.strip()
            if not st: continue
            if '::' in st:
                t, u = st.split('::', 1)
                if ('d_%d' % jhash(u.strip())) in dead or ('x_%d' % jhash(u.strip())) in dead:
                    dk += 1; continue
            keep.append(st)
        r['exploreUrl'] = '&&'.join(keep)
    # 2) 栏目实测维度表(按标题), 随书源走
    tm = tk_maps.get('tk_%d' % jhash(r['bookSourceUrl']))
    if tm:
        try:
            m = {k: v for k, v in json.loads(tm).items() if v}
            if m: r['exploreKindChars'] = json.dumps(m, ensure_ascii=False); tagged += 1
        except Exception:
            pass
    r['lastUpdateTime'] = now
    out.append(r)

OUT = r'W:/Others/Incoming/PRJ/Reader3pic/shareBookSource.json'
with io.open(OUT, 'w', encoding='utf-8') as f:
    json.dump(out, f, ensure_ascii=False)
print('源', len(out), '| 剔除死栏目', dk, '| 清空全死源', ds, '| 带实测维度表', tagged)
