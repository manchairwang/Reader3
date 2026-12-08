# -*- coding: utf-8 -*-
import json, re, sqlite3, io, sys, time, html
sys.stdout.reconfigure(encoding='utf-8', errors='replace')

s = open('cache_v11.xml', encoding='utf-8', errors='replace').read()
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

db = sqlite3.connect('D:/Prj/ReaderWithPic/explore_test/legado_v11.db')
cols = [r[1] for r in db.execute("PRAGMA table_info(book_sources)")]
rows = db.execute("select * from book_sources where enabledExplore=1 or (exploreUrl is not null and exploreUrl != '')").fetchall()
now = int(time.time() * 1000)
alive_new = {x['url'] for x in json.load(open('new_alive.json', encoding='utf-8'))}
new_all = {x['bookSourceUrl'] for x in json.load(open(r'W:/Others/Incoming/PRJ/Reader3pic/new_sources_146.json', encoding='utf-8'))}
dropped_new = 0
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

    # 合并: 旧表(可能带死标记) + 本次重建(准确), 本次优先
    old = {}
    try:
        old = json.loads(r.get('exploreKindChars') or '{}')
    except Exception:
        old = {}
    merged = dict(old) if isinstance(old, dict) else {}
    merged.update(m)
    # 丢掉 (标题#序号) 指向不存在栏目的键
    valid = set()
    st2 = (r.get('exploreUrl') or '').strip()
    if st2.startswith('['):
        try:
            for i, k in enumerate(json.loads(st2)):
                if isinstance(k, dict):
                    valid.add('%s#%d' % (k.get('title') or '', i))
        except Exception:
            valid = set()
    if valid:
        merged = {k: v for k, v in merged.items() if k in valid}
    if merged:
        r['exploreKindChars'] = json.dumps(merged, ensure_ascii=False)
        tagged += 1
        deadmark += sum(1 for v in merged.values() if v == '-')
    else:
        r.pop('exploreKindChars', None)
    #新源: 体检没抓到过书的直接不导出(146 个里 97 个是死的), 活的打个标记组
    if r['bookSourceUrl'] in new_all:
        if r['bookSourceUrl'] not in alive_new:
            dropped_new += 1
            continue
        g = (r.get('bookSourceGroup') or '').strip()
        r['bookSourceGroup'] = (g + ',🆕新增') if g else '🆕新增'
    r['lastUpdateTime'] = now
    out.append(r)

OUT = r'W:/Others/Incoming/PRJ/Reader3pic/shareBookSource.json'
with io.open(OUT, 'w', encoding='utf-8') as f:
    json.dump(out, f, ensure_ascii=False)
print('丢弃死新源', dropped_new)
print('源', len(out), '| 静态删死栏目', stripped, '| 死标记总数', deadmark,
      '| 带实测维度表', tagged, '| 大小%.1fMB' % (len(open(OUT,'rb').read())/1048576))
