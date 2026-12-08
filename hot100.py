# -*- coding: utf-8 -*-
"""2026 热门书候选: 大范围搜索聚合(只出候选, 人工收敛)"""
import json, re, sys, io, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from concurrent.futures import ThreadPoolExecutor
import mcp

sys.stdout.reconfigure(encoding='utf-8', errors='replace')

PLAT = ["起点", "番茄", "七猫", "晋江", "纵横", "QQ阅读", "微信读书", "刺猬猫", "17K", "知乎盐选"]
Q = []
for p in PLAT:
    for y in ["2026年", "2026 "]:
        Q += [f"{y}{p}小说排行榜 前十", f"{y}{p}热门小说 完结 推荐"]
Q += [
    "2026年网络小说年度榜 赤戟", "2026年龙空 年度十佳", "2026年最火网文",
    "2026年小说月票榜 总榜", "2026年畅销榜 小说 前十", "2026年新书榜 黑马",
    "2026年玄幻小说 完本 推荐", "2026年都市小说 排行榜 前十", "2026年悬疑推理小说 推荐",
    "2026年历史穿越小说 排行榜", "2026年仙侠小说 完本 推荐", "2026年女频小说 排行榜 前十",
    "2026年科幻末世小说 推荐", "2026年游戏竞技小说 排行榜", "2026年无限流小说 推荐",
]
TITLE_RE = re.compile(r'《([^》]{2,24})》')
BAD = ('排行', '榜单', '推荐', '盘点', '大全', '合集', '系列', '专题', '小说', '简介')


def hits(q):
    out = []
    for r in mcp.search(q, n=10):
        out.append((r.get('title', ''), r.get('snippet') or '', r.get('url', '')))
    return out


if __name__ == '__main__':
    freq, ctx = {}, {}
    with ThreadPoolExecutor(max_workers=6) as ex:
        for i, rows in enumerate(ex.map(hits, Q)):
            for title, snip, url in rows:
                blob = title + ' ' + snip
                for t in TITLE_RE.findall(blob):
                    t = t.strip()
                    if not re.search(r'[\u4e00-\u9fa5]', t) or any(w in t for w in BAD):
                        continue
                    freq[t] = freq.get(t, 0) + 1
                    ctx.setdefault(t, blob[:220])
            print('q', i + 1, '/', len(Q), '累积', len(freq), flush=True)
    top = sorted(freq.items(), key=lambda kv: (-kv[1], kv[0]))
    io.open('hot_candidates.json', 'w', encoding='utf-8').write(
        json.dumps([[t, c, ctx.get(t, '')] for t, c in top], ensure_ascii=False, indent=1))
    for t, c in top[:160]:
        print(c, t, '|', re.sub(r'\s+', ' ', ctx.get(t, ''))[:90])
