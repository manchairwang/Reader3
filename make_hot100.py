# -*- coding: utf-8 -*-
"""ranks.json -> 2026 热门 100 本清单(App 探测用的书名表 + 人看的说明文件)"""
import json, re, sys, io

sys.stdout.reconfigure(encoding='utf-8', errors='replace')

DROP = {'作品', '字数', '默认', '简介', '连载', '完本'}
# 榜单可信度: 月票/畅销/新书 = 真金白银, 推荐/字数/更新榜水分大
COL_W = {'月票榜': 3, '畅销榜': 3, '新书榜': 3, '24h畅销': 3,
         '阅读榜': 2, '阅读指数榜': 2, '每月榜单': 2, '季度榜单': 2,
         '推荐榜': 1, '总推荐榜': 1, '月推荐榜': 1, '周推荐榜': 1, '更新榜': 1,
         '半年榜单': 1, '总字数榜': 0.5, '男总字数': 0.5}
BLURB_MAX = 60


W_GOOD = ('讲述了', '讲述', '主角', '穿越', '重生', '成为', '一个', '世界', '故事')


def one_sentence(blurb, title):
    b = re.sub(r'\s+', ' ', blurb or '').strip()
    b = re.sub(r'^《?%s》?' % re.escape(title), '', b).strip()
    if not b:
        return ''
    cands = [x.strip() for x in re.split(r'(?<=[。！？])', b) if len(x.strip()) >= 10]
    # 优先"像简介"的句子: 预告/宣传/引号打头的一律不要
    good = [c for c in cands if any(w in c for w in W_GOOD)
            and not c.startswith(('“', '”', '"', '《', '动画', '欢迎'))]
    pick = (good or cands or [b])[0]
    return pick if len(pick) <= BLURB_MAX else pick[:BLURB_MAX] + '…'


def main():
    rows = json.load(open('ranks.json', encoding='utf-8'))
    #镜像源(起点中文/起点男频/起点中文x)榜单内容相同, 按(栏目,书名)去重,
    #否则同一本书在 3 个镜像里各算一次, 把起点系顶到全站第一
    seen = set()
    uniq = []
    for r in rows:
        k = (r.get('column') or '', r.get('title') or '')
        if k in seen:
            continue
        seen.add(k)
        uniq.append(r)
    rows = uniq
    agg = {}
    for r in rows:
        t = (r.get('title') or '').strip()
        if len(t) < 2 or t in DROP:
            continue
        a = agg.setdefault(t, {'cols': 0, 'best': 99, 'plat': [], 'blurb': '', 'author': '',
                               'colsname': set()})
        a['cols'] += COL_W.get(r.get('column') or '', 1)
        a['best'] = min(a['best'], r['rank'])
        p = r.get('platform') or ''
        if p and p not in a['plat']:
            a['plat'].append(p)
        a['colsname'].add(r.get('column') or '')
        if not a['author']:
            a['author'] = r.get('author') or ''
        if not a['blurb'] and r.get('blurb'):
            a['blurb'] = r['blurb']
    ranked = sorted(agg.items(), key=lambda kv: (-kv[1]['cols'], kv[1]['best'], kv[0]))[:100]

    lines = ['2026 全网热门中文小说 100 本',
             '（来源：起点/起点男频/晋江/纵横/QQ阅读/塔读榜单实测抓取，按入榜次数与最好名次排序；'
             '简介为站点原文首句）', '']
    titles = []
    for i, (t, a) in enumerate(ranked, 1):
        titles.append(t)
        plat = '、'.join(sorted({p.replace('🥥', '').replace('💰', '').strip() for p in a['plat']}))
        desc = one_sentence(a['blurb'], t)
        line = f'{i:3d}. 《{t}》 {a["author"]} · {plat}'
        lines.append(line)
        lines.append(f'     {desc or "（站点未提供简介）"}')
    io.open('hot100.txt', 'w', encoding='utf-8').write('\n'.join(titles) + '\n')
    io.open('2026热门小说100本.txt', 'w', encoding='utf-8').write('\n'.join(lines) + '\n')
    no_blurb = sum(1 for _, a in ranked if not one_sentence(a['blurb'], _))
    print('写出 hot100.txt', len(titles), '本; 无简介', no_blurb)


if __name__ == '__main__':
    main()
