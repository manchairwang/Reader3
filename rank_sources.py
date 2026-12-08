# -*- coding: utf-8 -*-
"""hothit.json -> 书源排名, 回写 shareBookSource.json(customOrder + 分组标记)

命中判定必须严: 站点搜不到时会返回一条"没有找到包含：X的小说"的假书,
它的书名包含搜索词, 宽松匹配会把"搜不到"算成"搜到"(实测 3 个站因此拿到满分)。
"""
import json, re, sys, io, os, shutil, time

sys.stdout.reconfigure(encoding='utf-8', errors='replace')

SRC = r'W:/Others/Incoming/PRJ/Reader3pic/shareBookSource.json'
BAD = ('没有找到', '未找到', '未收录', '抱歉', '搜索结果', '无结果', '不含', '请输入', '暂无')
TOP_TAG = '🏆热门榜Top'
# 不是阅读站: 词典/图片/短剧/漫画站的"搜索"会把搜索词原样回显成一条结果,
# 命中率必然 100%, 排进榜里就是假承诺(实测 海词词典/百度图片 满分满分)
NOT_BOOK = ('词典', '图片', '短剧', '漫画', '听书', '音乐', '视频', '影视', '壁纸')


def strict_ok(title, name):
    n = (name or '').strip()
    if not n or any(b in n for b in BAD):
        return False
    if n == title:
        return True
    if n.startswith(title):
        return len(n) <= len(title) + 10
    # 站点常截断书名或去标点, 但至少得覆盖搜索词的大半
    if title.startswith(n) and len(n) >= max(4, int(len(title) * 0.75)):
        return True
    return False


def main():
    hits_raw = json.load(open('hothit.json', encoding='utf-8'))
    titles = [l.strip() for l in io.open('hot100.txt', encoding='utf-8') if l.strip()]
    before = [(v['hits'], v['name']) for v in hits_raw.values()]
    rows = []
    skipped = 0
    for url, v in hits_raw.items():
        nm = v.get('name') or ''
        if any(w in nm for w in NOT_BOOK) or '特殊' in (v.get('group') or ''):
            skipped += 1
            continue
        ok = [b for b in v.get('books') or [] if any(strict_ok(t, b) for t in titles)]
        rows.append({
            'url': url, 'name': v.get('name') or '', 'group': v.get('group') or '',
            'hits': len(ok), 'tested': v.get('tested', 0), 'ms': v.get('ms', 0),
            'books': ok[:20],
        })
    rows.sort(key=lambda r: (-r['hits'], r['ms']))
    good = [r for r in rows if r['hits'] > 0]
    print(f'跳过非阅读站 {skipped} 源')
    print(f'测过 {len(rows)} 源; 严格判据下有命中 {len(good)} 源; '
          f'满分(≥50) {sum(1 for r in rows if r["hits"] >= 50)} 源')
    for r in rows[:40]:
        print(f'{r["hits"]:3d}  {r["name"][:24]:24s} {r["group"][:18]:18s} {r["books"][:3]}')

    # 回写: customOrder = 排名(命中多的在前), 前 20 名挂标记
    #先还原到未打标版本再读: 否则上一轮打的 Top 标记(含后来被排除的站)会留在内存里
    if os.path.exists('shareBookSource.before-rank.json'):
        shutil.copy('shareBookSource.before-rank.json', SRC)
    data = json.load(open(SRC, encoding='utf-8'))
    idx = {r['url']: i for i, r in enumerate(rows)}
    stamp = int(time.time() * 1000)
    #没测到的源排后面, 保留它们之间的相对顺序(原始 customOrder), 绝不插到测过的前面
    tail = 5000
    for s in data:
        u = s['bookSourceUrl']
        i = idx.get(u)
        if i is None:
            tail += 1
            s['customOrder'] = tail
            continue
        s['customOrder'] = i + 1
        s['lastUpdateTime'] = stamp
        g = [x for x in (s.get('bookSourceGroup') or '').split(',') if x]
        g = [x for x in g if not x.startswith(TOP_TAG)]
        if i < 20 and rows[i]['hits'] > 0:
            g.insert(0, TOP_TAG)
        s['bookSourceGroup'] = ','.join(dict.fromkeys(g))
    if not os.path.exists('shareBookSource.before-rank.json'):
        shutil.copy('shareBookSource.before-rank.json', 'shareBookSource.keep.json')
    io.open(SRC, 'w', encoding='utf-8').write(json.dumps(data, ensure_ascii=False, indent=1))
    json.dump(rows, open('source_rank.json', 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('已回写', SRC, '; 明细 source_rank.json')


if __name__ == '__main__':
    main()
