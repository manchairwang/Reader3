# -*- coding: utf-8 -*-
"""全站重扫后的导出: 只留可用站点、可用栏目、可用排序方式。
- 静态栏目(exploreUrl 是 JSON 数组): 删死栏目, 重建标题#序号 表
- @js 栏目(exploreUrl 是脚本): 删不掉, 留 "-" 标记让 App 运行时隐藏
- 一个栏目都没活的站点: 整个不导出
"""
import json, re, sqlite3, io, sys, time, html
sys.stdout.reconfigure(encoding='utf-8', errors='replace')

CACHE = 'cache_v12.xml'
DB = 'D:/Prj/ReaderWithPic/explore_test/legado_v12.db'
OUT = r'W:/Others/Incoming/PRJ/Reader3pic/shareBookSource.json'

s = open(CACHE, encoding='utf-8', errors='replace').read()
tk_raw = {k: html.unescape(v) for k, v in
          re.findall(r'<string name="(tk_-?\d+)">([^<]*)</string>', s)}


def jhash(u):
    h = 0
    for c in u: h = (31 * h + ord(c)) & 0xFFFFFFFF
    return h - (1 << 32) if h >= 1 << 31 else h


db = sqlite3.connect(DB)
cols = [r[1] for r in db.execute("PRAGMA table_info(book_sources)")]
rows = db.execute("select * from book_sources").fetchall()
now = int(time.time() * 1000)

out = []
drop_src = 0
drop_kind = 0
kept_kinds = 0
tagged = 0
dims_total = 0
for row in rows:
    r = dict(zip(cols, row))
    for b in ('enabled', 'enabledExplore', 'enabledCookieJar'):
        if b in r and r[b] is not None:
            r[b] = bool(r[b])
    for col in ('ruleSearch', 'ruleExplore', 'ruleBookInfo', 'ruleToc', 'ruleContent', 'ruleReview'):
        v = r.get(col)
        if isinstance(v, str) and v.strip() in ('', 'null'):
            r[col] = None

    eu = r.get('exploreUrl') or ''
    if not eu.strip():
        # 没有发现页的源(只能搜索): 测不了, 原样保留
        r.pop('exploreKindChars', None)
        r['lastUpdateTime'] = now
        out.append(r)
        continue

    tm = {}
    try:
        tm = json.loads(tk_raw.get('tk_%d' % jhash(r['bookSourceUrl']), '{}'))
    except Exception:
        tm = {}
    if not isinstance(tm, dict):
        tm = {}

    def kind_key(title, idx):
        return '%s#%d' % (title or '', idx)

    st = eu.strip()
    if st.startswith('['):
        # 静态栏目: 按序号删死栏目并重排
        try:
            arr = json.loads(st)
            assert isinstance(arr, list)
        except Exception:
            arr = None
        if arr is not None:
            kept, kmap, dropped = [], {}, 0
            for i, k in enumerate(arr):
                if not isinstance(k, dict):
                    continue
                val = tm.get(kind_key(k.get('title'), i))
                if val == '-':
                    dropped += 1
                    continue
                ni = len(kept)
                kept.append(k)
                if val is not None:
                    kmap[kind_key(k.get('title'), ni)] = val
            if not kept:
                drop_src += 1
                continue
            if dropped:
                r['exploreUrl'] = json.dumps(kept, ensure_ascii=False)
                drop_kind += dropped
                if kmap:
                    r['exploreKindChars'] = json.dumps(kmap, ensure_ascii=False)
                    tagged += 1
                    dims_total += sum(1 for v in kmap.values() if v)
                else:
                    r.pop('exploreKindChars', None)
            else:
                alive_map = {k: v for k, v in tm.items() if v is not None}
                if alive_map:
                    r['exploreKindChars'] = json.dumps(alive_map, ensure_ascii=False)
                    tagged += 1
                    dims_total += sum(1 for v in alive_map.values() if v)
                else:
                    r.pop('exploreKindChars', None)
            kept_kinds += len(kept)
    else:
        # @js 栏目: 保留脚本, 死栏目记 "-", 由 App 运行时按标题隐藏
        alive_map = {k: v for k, v in tm.items() if v is not None}
        if not alive_map:
            # 一个栏目都没测出来: 不导出(测不了的脚本源留着也是白占位)
            drop_src += 1
            continue
        if all(v == '-' for v in alive_map.values()):
            drop_src += 1
            continue
        r['exploreKindChars'] = json.dumps(alive_map, ensure_ascii=False)
        tagged += 1
        dims_total += sum(1 for v in alive_map.values() if v)

    r['lastUpdateTime'] = now
    out.append(r)

with io.open(OUT, 'w', encoding='utf-8') as f:
    json.dump(out, f, ensure_ascii=False)
print('导出源 %d | 丢弃死源 %d | 删死栏目 %d | 保留栏目 %d | 带维度表 %d 源 | 有排序维度 %d 栏 | %.1fMB'
      % (len(out), drop_src, drop_kind, kept_kinds, tagged, dims_total,
         len(open(OUT, 'rb').read()) / 1048576))
