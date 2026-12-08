# -*- coding: utf-8 -*-
import json, sys, re
K = 'sk-4a9487328faacff4-d5e5f6-932e7e52'
SID = sys.argv[4] if len(sys.argv) > 4 else None
def repair(s):
    try:
        r = s.encode('gbk','ignore').decode('utf-8','ignore')
        return r if r.count('\u4e00') >= 0 and len(r) else s
    except Exception:
        return s
def post(payload, sid):
    import subprocess
    cmd = ['curl','-s','-m','180','-X','POST','http://win:20128/api/mcp/stream',
           '-H','Authorization: Bearer '+K, '-H','Content-Type: application/json',
           '-H','Accept: application/json, text/event-stream']
    if sid: cmd += ['-H','Mcp-Session-Id: '+sid]
    cmd += ['-d', json.dumps(payload)]
    r = subprocess.run(cmd, capture_output=True, text=True, encoding='utf-8', errors='replace')
    out = r.stdout.strip()
    if out.startswith('data: '): out = out[6:]
    return json.loads(out)
def fetch(url, provider='firecrawl', sid=None):
    o = post({'jsonrpc':'2.0','id':9,'method':'tools/call',
              'params':{'name':'omniroute_web_fetch','arguments':{'url':url,'format':'markdown','provider':provider}}}, sid)
    txt = o['result']['content'][0]['text']
    try:
        inner = json.loads(txt); c = inner.get('content') or ''
    except Exception:
        c = txt
    m = repair(c)
    if sum(1 for ch in c if '\u4e00' <= ch <= '\u9fff') < 20 and sum(1 for ch in m if '\u4e00' <= ch <= '\u9fff') > 20:
        c = m
    return c
if __name__ == '__main__':
    c = fetch(sys.argv[1], sys.argv[3] if len(sys.argv)>3 else 'firecrawl', SID)
    open(sys.argv[2],'w',encoding='utf-8').write(c)
    print('len', len(c)); print(c[:600])
