# -*- coding: utf-8 -*-
# OmniRoute MCP client: round-robin win/cat; send ASCII-escaped JSON (non-escaped CJK gets decoded as GBK)
import json, subprocess, itertools, re
NODES = [("win", "sk-4a9487328faacff4-d5e5f6-932e7e52"),
         ("cat", "sk-50c670b4ee8b2e16-824c18-748d9f2c")]
_rr = itertools.count()

def _curl(args, data):
    cmd = ["curl", "-s", "-m", "180", "-X", "POST", "http://%s:20128/api/mcp/stream" % args[0],
           "-H", "Authorization: Bearer " + args[1],
           "-H", "Content-Type: application/json",
           "-H", "Accept: application/json, text/event-stream"]
    if len(args) > 2: cmd += ["-H", "Mcp-Session-Id: " + args[2]]
    cmd += ["--data-binary", json.dumps(data, ensure_ascii=True)]
    r = subprocess.run(cmd, capture_output=True, text=True, encoding='utf-8', errors='replace')
    out = r.stdout.strip()
    for line in out.splitlines():
        line = line.strip()
        if line.startswith("data: "):
            return line[6:]
    return out

def _session(host, key):
    cmd = ["curl", "-s", "-D", "-", "-o", "/dev/null", "-m", "25", "-X", "POST",
           "http://%s:20128/api/mcp/stream" % host,
           "-H", "Authorization: Bearer " + key, "-H", "Content-Type: application/json",
           "-H", "Accept: application/json, text/event-stream",
           "--data-binary", json.dumps({"jsonrpc":"2.0","id":1,"method":"initialize","params":{
               "protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"zcode","version":"1"}}},
               ensure_ascii=True)]
    r = subprocess.run(cmd, capture_output=True, text=True, encoding='utf-8', errors='replace')
    m = re.search(r"[Mm]cp-[Ss]ession-[Ii]d:\s*(\S+)", r.stdout)
    return m.group(1) if m else None

def call(tool, arguments, tries=2):
    """返回 (status, text) ; text 是工具输出原文"""
    start = next(_rr)
    last = None
    for i in range(tries):
        host, key = NODES[(start + i) % len(NODES)]
        sid = _session(host, key)
        if not sid: continue
        raw = _curl((host, key, sid), {"jsonrpc":"2.0","id":9,"method":"tools/call",
                                       "params":{"name":tool,"arguments":arguments}})
        try:
            o = json.loads(raw)
            txt = o["result"]["content"][0]["text"]
            if o["result"].get("isError"): last = txt; continue
            return ("ok", txt)
        except Exception:
            last = raw
    return ("err", last or "no response")

def search(query, provider=None, n=3):
    args = {"query": query, "max_results": n}
    if provider: args["provider"] = provider
    st, txt = call("omniroute_web_search", args)
    if st != "ok": return []
    o = _load(txt)
    return (o or {}).get("results", [])

def _load(txt):
    try: return json.loads(txt)
    except Exception: pass
    m = re.search(r'"preview"\s*:\s*"(.*)$', txt, re.S)
    if not m: return None
    prev = m.group(1)
    try: prev = json.loads('"' + prev[:prev.rfind('"')] + '"')
    except Exception: return None
    try: return json.loads(prev)
    except Exception: return None

if __name__ == "__main__":
    import sys
    for r in search(sys.argv[1], n=3):
        print("-", r.get('title','')[:60], "|", r.get('url','')[:60])
        print("  ", re.sub(r'\s+',' ', r.get('snippet') or '')[:200])
