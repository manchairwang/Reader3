# -*- coding: utf-8 -*-
"""rank_new_sources.py — 把设备导出的 hothit.json 命中结果并进 书源命中率排名.json

命中率一律用 hits/tested(每站实测书名数不同: 老数据 100 本, 新一轮 200 本),
不拿绝对命中数排名, 否则书名多的站白占便宜。

用法: py -3 rank_new_sources.py <hothit.json> <hotlists.json> [--apply]

--apply 时才把 Top 标记写回 shareBookSource.json(不动 customOrder, 避免打乱老源人工顺序)
"""
import json, os, sys

sys.stdout.reconfigure(encoding='utf-8', errors='replace')

PUB = r'W:/Others/Incoming/PRJ/Reader3pic/'
RANK = PUB + '书源命中率排名.json'
SHARE = PUB + 'shareBookSource.json'
BAD = ('没有找到', '未找到', '未收录', '抱歉', '搜索结果', '无结果', '不含', '请输入', '暂无')
NOT_BOOK = ('词典', '图片', '短剧', '漫画', '听书', '音乐', '视频', '影视', '壁纸')
TOP_TAG = '🏆热门榜Top'
MIN_TESTED = 60          # 样本太小不算质量
TOP_N = 20               # Top 标记只给命中率前 20 名, 老脚本同样是前 20 名的意思


def strict_ok(title, name):
    """站点搜不到时爱回一条'没有找到包含:X的小说', 它的书名含搜索词, 宽松匹配会把失败算成命中"""
    n = (name or '').strip()
    if not n or any(b in n for b in BAD):
        return False
    if n == title:
        return True
    if n.startswith(title):
        return len(n) <= len(title) + 10
    if title.startswith(n) and len(n) >= max(4, int(len(title) * 0.75)):
        return True
    return False


def main():
    hit_path, list_path = sys.argv[1], sys.argv[2]
    apply = '--apply' in sys.argv
    hits = json.load(open(hit_path, encoding='utf-8'))
    lists = json.load(open(list_path, encoding='utf-8'))
    y2026 = set(lists['2026'])
    y2025 = set(lists['2025'])

    rank = {r['url']: r for r in json.load(open(RANK, encoding='utf-8'))}
    share = {s['bookSourceUrl']: s for s in json.load(open(SHARE, encoding='utf-8'))}

    rows = []
    for url, v in hits.items():
        nm = v.get('name') or ''
        if any(w in nm for w in NOT_BOOK) or '特殊' in (v.get('group') or ''):
            continue
        ok26 = [b for b in (v.get('books') or []) if any(strict_ok(t, b) for t in y2026)]
        ok25 = [b for b in (v.get('books') or []) if any(strict_ok(t, b) for t in y2025)]
        ok = list(dict.fromkeys(ok26 + ok25))
        tested = v.get('tested') or 0
        if tested <= 0:
            continue
        rows.append({
            'url': url, 'name': nm, 'group': v.get('group') or '',
            'hits': len(ok), 'tested': tested, 'ms': v.get('ms', 0),
            'ratio': round(len(ok) / tested, 3),
            'hit2026': len(ok26),
            'hit2025': len(ok25),
            'books': ok[:20],
        })
    rows.sort(key=lambda r: (-r['ratio'], -r['hits'], r['ms']))

    for r in rows:
        rank[r['url']] = r
    json.dump(sorted(rank.values(), key=lambda r: (-(r.get('ratio') or (r.get('hits', 0) / max(1, r.get('tested', 1)))), -r.get('hits', 0))),
              open(RANK, 'w', encoding='utf-8', newline='\n'), ensure_ascii=False, indent=1)

    solid = [r for r in rows if r['tested'] >= MIN_TESTED]
    news = [r for r in solid if r['url'] in share and '旧版补入' in (share[r['url']].get('bookSourceGroup') or '')]
    print(f'实测源 {len(rows)}, 样本足够(≥{MIN_TESTED}本) {len(solid)}, 其中新源 {len(news)}')
    print(f'新源里有命中 {sum(1 for r in news if r["hits"] > 0)} 个; 进前 {TOP_N} 名的 '
          f'{sum(1 for r in solid[:TOP_N] if r["url"] in share and "旧版补入" in (share[r["url"]].get("bookSourceGroup") or ""))} 个')
    print(f'\n{"命中率":>6} {"命中/实测":>9} {"2026":>5} {"2025":>5}  {"源名":24} 样例')
    for r in news[:25]:
        print(f'{r["ratio"]:6.1%} {r["hits"]}/{r["tested"]:<8} {r["hit2026"]:>5} {r["hit2025"]:>5}  '
              f'{r["name"][:24]:24} {",".join(r["books"][:3])}')

    if not apply:
        print('\n未加 --apply, share 未改')
        return

    # 只改分组标记: customOrder 由合并脚本按追加顺序给, 重排会打乱老源的人工顺序
    # Top 只给命中率前 TOP_N 名, 其余一律摘掉(包括老脚本按命中数挂的)
    top = {r['url'] for r in solid[:TOP_N]}
    data = json.load(open(SHARE, encoding='utf-8'))
    tagged = cleared = 0
    for s in data:
        g = [x for x in (s.get('bookSourceGroup') or '').split(',') if x.strip()]
        if s['bookSourceUrl'] in top:
            if TOP_TAG not in g:
                g.insert(0, TOP_TAG)
                tagged += 1
        elif TOP_TAG in g:
            g = [x for x in g if x != TOP_TAG]
            cleared += 1
        s['bookSourceGroup'] = ','.join(dict.fromkeys(g))
    json.dump(data, open(SHARE, 'w', encoding='utf-8', newline='\n'), ensure_ascii=False, indent=1)
    print(f'{TOP_TAG} 新挂 {tagged} 个, 摘掉 {cleared} 个; 已回写', SHARE, round(os.path.getsize(SHARE) / 1e6, 1), 'MB')


if __name__ == '__main__':
    main()
