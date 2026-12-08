#!/bin/bash
# usage: mcp.sh <method> <params-json> [session-id]
K=sk-4a9487328faacff4-d5e5f6-932e7e52
H=(-H "Authorization: Bearer $K" -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream")
if [ -n "$3" ]; then H+=(-H "Mcp-Session-Id: $3"); fi
curl -s -m 120 -X POST http://win:20128/api/mcp/stream "${H[@]}" \
  -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"$1\",\"params\":$2}" | sed -n 's/^data: //p'
