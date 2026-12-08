# -*- coding: utf-8 -*-
"""从 App 的发现页抓各站榜单: 书名/作者/字数/票数/分类/简介, 作为"2026 全网热门"的权威候选

比搜索引擎聚合可靠: 榜单是站点自己的排序, 带平台来源, 简介也是站点原文。
"""
import json, re, subprocess, sys, time

sys.stdout.reconfigure(encoding='utf-8', errors='replace')
ADB = ['adb', '-s', '192.168.1.11:5555', 'shell']
ACT = 'io.legado.app.debug/io.legado.app.ui.book.explore.ExploreShowActivity'
SRC = r'W:/Others/Incoming/PRJ/Reader3pic/shareBookSource.json'

WANT = [
    ('起点男频', '月票榜'), ('起点男频', '畅销榜'), ('起点男频', '新书榜'),
    ('起点男频', '阅读榜'), ('起点男频', '推荐榜'), ('起点男频', '更新榜'),
    ('起点中文', '月票榜'), ('起点中文', '畅销榜'), ('起点中文', '推荐榜'),
    ('QQ阅读[男频]', '月票榜'), ('QQ阅读[男频]', '畅销榜'), ('QQ阅读[男频]', '推荐榜'),
    ('纵横中文网', '月票榜'), ('纵横中文网', '24h畅销'), ('纵横中文网', '新书榜'),
    ('晋江文学', '每月榜单'), ('晋江文学', '季度榜单'), ('晋江文学', '半年榜单'),
    ('塔读文学', '男'),
]


def sh(cmd, t=60):
    return subprocess.run(ADB + [cmd], capture_output=True, text=True,
                          encoding='utf-8', errors='replace', timeout=t).stdout


def q(x):
    return "'" + str(x).replace("'", "'\\''") + "'"


def dump():
    sh('uiautomator dump /sdcard/r.xml >/dev/null 2>&1')
    return sh('cat /sdcard/r.xml')


def pick():
    data = json.load(open(SRC, encoding='utf-8'))
    out, seen = [], set()
    for s in data:
        name = s.get('bookSourceName') or ''
        eu = (s.get('exploreUrl') or '').strip()
        if not eu.startswith('['):
            continue
        try:
            kinds = json.loads(eu)
        except Exception:
            continue
        for wsrc, wkind in WANT:
            if wsrc not in name:
                continue
            for k in kinds:
                if not isinstance(k, dict):
                    continue
                t = k.get('title') or ''
                u = k.get('url') or ''
                if wkind in t and u and (name, t) not in seen:
                    seen.add((name, t))
                    out.append((name, s['bookSourceUrl'], t, u))
    return out[:20]


def records(xml):
    seq = [re.sub(r'&#\d+;', '', x).strip() for x in re.findall(r'text="([^"]*)"', xml)]
    seq = [x for x in seq if x]
    rows, cur = [], None
    for i, t in enumerate(seq):
        if t.startswith('作者') and i > 0:
            cur = {'title': seq[i - 1].strip(), 'author': t.split('：', 1)[-1].strip()}
            rows.append(cur)
            continue
        if cur is None:
            continue
        if t.startswith('简介'):
            cur['blurb'] = t.split('：', 1)[-1].strip()
        elif t.endswith('万字') or '万月票' in t:
            cur.setdefault('meta', []).append(t)
        elif 'blurb' not in cur:
            cur.setdefault('cat', []).append(t)
    return [r for r in rows if r.get('title')]


if __name__ == '__main__':
    jobs = pick()
    print('栏目', len(jobs), flush=True)
    out = []
    for i, (name, surl, title, url) in enumerate(jobs, 1):
        if len(url) > 3000:
            continue
        sh('am start -n %s -f 0x10008000 --es exploreName %s --es sourceUrl %s --es exploreUrl %s'
           % (ACT, q(title), q(surl), q(url)))
        time.sleep(10)
        rows, seen_t = [], set()
        for page in range(5):  # 一屏 5 本, 滚动抓 5 屏 ≈ 25 本
            for r in records(dump()):
                if r['title'] in seen_t:
                    continue
                seen_t.add(r['title'])
                rows.append(r)
            sh('input swipe 540 1500 540 700 400')
            time.sleep(3)
        for rank, r in enumerate(rows, 1):
            r['platform'] = name
            r['column'] = title
            r['rank'] = rank
        out += rows
        print(f'{i:2d} {name[:12]:12s} {title[:8]:8s} -> {len(rows)} 本  {[r["title"] for r in rows[:4]]}',
              flush=True)
    json.dump(out, open('ranks.json', 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('写出 ranks.json', len(out))
