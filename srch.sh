#!/bin/bash
# $1=outfile $2=query $3=provider
./mcp2.sh omniroute_web_search "{\"query\":$(python -c "import json,sys;print(json.dumps(sys.argv[1]))" "$2"),\"max_results\":8,\"provider\":\"${3:-exa-search}\"}" > "$1"
