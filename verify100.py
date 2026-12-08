# -*- coding: utf-8 -*-
"""抽检: 书源文件写的栏目维度 vs 真机进去后实际出现的排序按钮"""
import json, random, re, subprocess, sys, time
sys.stdout.reconfigure(encoding='utf-8', errors='replace')
ADB = ['adb', '-s', '192.168.1.11:5555', 'shell']
ACT = 'io.legado.app.debug/io.legado.app.ui.book.explore.ExploreShowActivity'
SRC = r'W:/Others/Incoming/PRJ/Reader3pic/shareBookSource.json'
N = 100

data = json.load(open(SRC, encoding='utf-8'))

def sh(cmd):
    return subprocess.run(ADB + [cmd], capture_output=True, text=True, timeout=120).stdout

def q(x): return "'" + str(x).replace("'", "'\''") + "'"

def live_screen():
    sh('uiautomator dump /sdcard/v.xml >/dev/null 2>&1')
    xml = sh('cat /sdcard/v.xml')
    txt = re.findall(r'text="([^"]*)"', xml)
    dims = ('字' if '字数' in txt else '') + ('评' if '评分' in txt else '')
    return dims, any(t.startswith('作者') for t in txt)

# 静态栏目源: 序号 -> (标题, url), 与文件里的 标题#序号 对齐
pool = []
for s in data:
    m = s.get('exploreKindChars')
    eu = s.get('exploreUrl') or ''
    if not m or not isinstance(eu, str) or not eu.strip().startswith('['):
        continue
    try:
        kinds = [k for k in json.loads(eu) if isinstance(k, dict) and k.get('url')]
        mp = json.loads(m)
    except Exception:
        continue
    for i, k in enumerate(kinds):
        key = '%s#%d' % (k.get('title') or '', i)
        val = mp.get(key)
        if val is None: continue
        if len(k['url']) > 3000: continue
        if (k.get('title') or '').startswith('ERROR:'): continue
        pool.append((s['bookSourceName'], s['bookSourceUrl'], k['title'], k['url'], val))

print('可抽检栏目(静态源+有文件记录):', len(pool))
random.seed(20251207)
live_pool = [p for p in pool if p[4] != '-']
dead_pool = [p for p in pool if p[4] == '-']
sample = (random.sample([p for p in live_pool if p[4]], min(70, len([p for p in live_pool if p[4]])))
          + random.sample([p for p in live_pool if p[4] == ''], min(30, len([p for p in live_pool if p[4] == '']))))
print('实测档:', len(sample), '| 死栏目存档:', len(dead_pool))

rows = []
for i, (name, surl, title, url, declared) in enumerate(sample, 1):
    sh('am start -n %s --es exploreName %s --es sourceUrl %s --es exploreUrl %s'
       % (ACT, q(title), q(surl), q(url)))
    time.sleep(9)
    got, books = live_screen()
    sh('input keyevent 4')
    ok = got == declared and books == bool(declared or True)
    rows.append((ok, name, title, declared, got, books))
    print('%3d %s %-16s %-16s 文件=%-4s 实测=%-4s 有书=%s'
          % (i, 'OK ' if ok else 'BAD', name[:16], (title or '')[:16],
             declared or '空', got or '无', books), flush=True)

bad = [r for r in rows if not r[0]]
print('\n==== 按钮抽检 %d/%d 一致, 不一致 %d ====' % (len(rows) - len(bad), len(rows), len(bad)))
for r in bad: print('  BAD %s / %s 文件=%s 实测=%s 有书=%s' % (r[1], r[2], r[3] or '空', r[4] or '无', r[5]))

# 死栏目: 静态源应已从 exploreUrl 里删掉
ds = random.sample(dead_pool, min(20, len(dead_pool)))
miss = 0
for name, surl, title, url, _ in ds:
    src = next(x for x in data if x['bookSourceUrl'] == surl)
    if url in (src.get('exploreUrl') or ''): miss += 1; print('  死栏目仍在文件里:', name, title)
print('死栏目抽查 %d 条, 仍在文件里的 %d 条' % (len(ds), miss))
