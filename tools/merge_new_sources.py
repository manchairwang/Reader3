# -*- coding: utf-8 -*-
"""merge_new_sources.py — 把设备导出的书源(含栏目体检结论)合并进 shareBookSource.json

用法: py -3 merge_new_sources.py <导出文件.json> [--dry]

规则:
1. share 里已有的条目: 原地更新 exploreKindChars / respondTime / lastUpdateTime,
   enabledExplore 只向上点亮(实测有栏目返回过书) —— 顺序、customOrder、分组不动
2. share 里没有的新站点: 追加到末尾(customOrder 顺延), 分组补 '📥旧版补入';
   栏目全部确认死的也加, 但 enabledExplore=false(发现页不显示, 想用可手动开)
"""
import json, os, re, sys, urllib.parse

sys.stdout.reconfigure(encoding='utf-8', errors='replace')

SHARE = r'W:/Others/Incoming/PRJ/Reader3pic/shareBookSource.json'
NEW_TAG = '📥旧版补入'
MAX_BYTES = 300_000  # 单条书源上限: 原 share 最大 284KB, 再大的都是内嵌巨型 jsLib


def host_of(url):
    """站点域名(去 www.), 用来判重; 伪地址(无 scheme)返回空"""
    m = re.match(r'^(https?://[^/#\s]+)', (url or '').strip())
    return urllib.parse.urlsplit(m.group(1)).netloc.lower().replace('www.', '') if m else ''


def has_alive(kind_chars_json):
    """有机会点亮的判据: 至少一个栏目实测返回过书(空串=有书无排序维度, '-'=死)"""
    try:
        d = json.loads(kind_chars_json or '{}')
    except Exception:
        return False
    return any(v != '-' for v in d.values())


def main():
    src = sys.argv[1]
    dry = '--dry' in sys.argv
    full = {s['bookSourceUrl']: s for s in json.load(open(src, encoding='utf-8')) if s.get('bookSourceUrl')}
    share = json.load(open(SHARE, encoding='utf-8'))
    seen = {s['bookSourceUrl'] for s in share}

    updated = lit = 0
    for s in share:
        f = full.get(s['bookSourceUrl'])
        if not f:
            continue
        if f.get('exploreKindChars'):
            s['exploreKindChars'] = f['exploreKindChars']
            updated += 1
        if f.get('respondTime') is not None:
            s['respondTime'] = f['respondTime']
        if f.get('lastUpdateTime'):
            s['lastUpdateTime'] = f['lastUpdateTime']
        if not s.get('enabledExplore') and has_alive(s.get('exploreKindChars')):
            s['enabledExplore'] = True
            lit += 1

    added, dead, big, dup = 0, 0, [], 0
    order = max((s.get('customOrder') or 0) for s in share) + 1
    # 同域名只收一条: 书源文件里常有 www.x.com / www.x.com#🎃 / www.x.com#@作者 这类同站变体
    best = {}
    for url in sorted(set(full) - seen):
        h = host_of(url)
        if not h:
            continue
        score = (('#' in url or '@' in url), len(url))
        if h not in best or score < best[h][0]:
            best[h] = (score, url)
    keep = {u for _, u in best.values()}
    for url in sorted(set(full) - seen):
        if url not in keep:
            dup += 1
            continue
        f = dict(full[url])
        for b in ('enabled', 'enabledExplore', 'enabledCookieJar'):
            f[b] = bool(f.get(b))  # DB 里是 0/1, share 用 true/false, 导入端统一
        alive = has_alive(f.get('exploreKindChars'))
        if not alive and not (f.get('exploreUrl') or '').strip() and not (f.get('searchUrl') or '').strip():
            continue  # 既没栏目也没搜索的站, 收进来是纯噪音
        if len(json.dumps(f, ensure_ascii=False)) > MAX_BYTES:
            big.append(f.get('bookSourceName') or url)  # 单条几 MB 的巨型 jsLib, 拖慢导入, share 一向不收
            continue
        if not alive:
            dead += 1
            f['enabledExplore'] = False
        g = (f.get('bookSourceGroup') or '').strip()
        f['bookSourceGroup'] = f'{g},{NEW_TAG}' if NEW_TAG not in g and g else (g or NEW_TAG)
        f['customOrder'] = order
        order += 1
        share.append(f)
        added += 1

    print(f'更新栏目标注 {updated} 条, 点亮发现开关 {lit} 条, 新增站点 {added} 条(其中栏目全死 {dead}), 同域名变体跳过 {dup}, 合计 {len(share)}')
    if big:
        print('跳过超大条目', len(big), ':', ', '.join(big[:5]))
    if dry:
        print('dry-run, 未写文件')
        return
    json.dump(share, open(SHARE, 'w', encoding='utf-8', newline='\n'),
              ensure_ascii=False, indent=1)
    print('已写', SHARE, round(os.path.getsize(SHARE) / 1e6, 1), 'MB')


if __name__ == '__main__':
    main()
