#!/usr/bin/env bash
# Places orders that produce 55 executions. Usage: scripts/trade.sh [base URL, default http://localhost:8080]
set -euo pipefail
url=${1:-http://localhost:8080}
run=$(date +%s)
post() { curl -sSf -o /dev/null -X POST "$url/api/v1/$1" -H 'Content-Type: application/json' -d "$2"; }
order() { post orders "{\"clientId\":\"$1\",\"clientOrderId\":\"$run-$2\",\"symbol\":\"E2E$run\",\"side\":\"$3\",\"orderType\":\"LIMIT\",\"quantity\":$4,\"limitPrice\":$5}"; }

post instruments "{\"symbol\":\"E2E$run\",\"name\":\"End to end\",\"assetType\":\"EQUITY\",\"currency\":\"USD\",\"tickSize\":0.01}"
for i in $(seq 25); do
  order maker-a "a$i" SELL 3 "100.$((i + 10))"
  order maker-b "b$i" SELL 2 "100.$((i + 10))"
  order taker "t$i" BUY 4 101 # fills one order fully and one partly
done
