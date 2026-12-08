#!/bin/bash
# $1=tool $2=args-json
# 两个 OmniRoute 节点轮转分担: win(有 exa) / cat(有 tavily)
HOSTS=("win:sk-4a9487328faacff4-d5e5f6-932e7e52:exa-search" "cat:sk-50c670b4ee8b2e16-824c18-748d9f2c:tavily-search")
CNT=/tmp/mcp_rr
n=$(cat $CNT 2>/dev/null || echo 0)
echo $(( (n+1) % ${#HOSTS[@]} )) > $CNT

pick() { echo "${HOSTS[$1]}" | cut -d: -f1; }
key()  { echo "${HOSTS[$1]}" | cut -d: -f2; }
prov() { echo "${HOSTS[$1]}" | cut -d: -f3; }

init() { # $1=host $2=key $3=hdrfile
  curl -s -D "$3" -o /dev/null -m 20 -X POST "http://$1:20128/api/mcp/stream" \
    -H "Authorization: Bearer $2" -H "Content-Type: application/json" \
    -H "Accept: application/json, text/event-stream" \
    -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"zcode","version":"1.0"}}}'
  grep -i "mcp-session-id" "$3" | tr -d '\r' | awk '{print $2}'
}
call() { # $1=host $2=key $3=sid $4=tool $5=args
  curl -s -m 180 -X POST "http://$1:20128/api/mcp/stream" -H "Authorization: Bearer $2" \
    -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
    -H "Mcp-Session-Id: $3" \
    -d "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"$4\",\"arguments\":$5}}" \
    | sed -n 's/^data: //p'
}

run() { # $1=index $2=tool $3=args
  local i=$1 h k p hr sid args
  h=$(pick $i); k=$(key $i); p=$(prov $i)
  args="$3"
  if printf '%s' "$args" | grep -q '"provider"'; then
    args=$(printf '%s' "$args" | sed -E "s/\"provider\"[[:space:]]*:[[:space:]]*\"[^\"]*\"/\"provider\":\"$p\"/")
  fi
  hr=/tmp/h.$$; sid=$(init "$h" "$k" "$hr"); rm -f "$hr"
  [ -z "$sid" ] && return 1
  call "$h" "$k" "$sid" "$2" "$args"
}

out=$(run $n "$1" "$2")
case "$out" in
  ""|*'"isError":true'*) out2=$(run $(( (n+1) % ${#HOSTS[@]} )) "$1" "$2"); [ -n "$out2" ] && out=$out2;;
esac
echo "$out"
