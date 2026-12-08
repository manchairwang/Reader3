# -*- coding: utf-8 -*-
import json, sys, re
sys.path.insert(0, '.')
import mcp
books = json.load(open('top100.json', encoding='utf-8'))[:100]
for i, b in enumerate(books, 1):
    snips = []
    for q in ('%s %s 小说 简介' % (b['title'], b['author']), '%s 小说 讲什么' % b['title']):
        try:
            rs = mcp.search(q, n=2)
        except Exception:
            rs = []
        for r in rs:
            t = re.sub(r'\s+', ' ', (r.get('snippet') or '') + ' ' + (r.get('title') or '')).strip()
            if len(t) > 40: snips.append(t[:400])
        if snips: break
    b['snippets'] = snips
    print(i, b['title'][:20], len(snips), flush=True)
    if i % 10 == 0:
        json.dump(books, open('books_blurbs.json','w',encoding='utf-8'), ensure_ascii=False, indent=1)
json.dump(books, open('books_blurbs.json','w',encoding='utf-8'), ensure_ascii=False, indent=1)
n = sum(1 for b in books if b['snippets'])
print('DONE', n, '/ 100')
