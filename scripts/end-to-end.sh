#!/usr/bin/env bash
# Starts the whole system, trades over HTTP, and reconciles both databases. Leaves the system running.
# Usage: scripts/end-to-end.sh     BUILD=--no-build uses images that already exist.
set -euo pipefail
cd "$(dirname "$0")/.."
docker compose up -d "${BUILD:---build}" --wait

run=$(date +%s)
post() { curl -sSf -o /dev/null -X POST "localhost:8080/api/v1/$1" -H 'Content-Type: application/json' -d "$2"; }
order() { post orders "{\"clientId\":\"$1\",\"clientOrderId\":\"$run-$2\",\"symbol\":\"E2E$run\",\"side\":\"$3\",\"orderType\":\"LIMIT\",\"quantity\":$4,\"limitPrice\":$5}"; }

post instruments "{\"symbol\":\"E2E$run\",\"name\":\"End to end\",\"assetType\":\"EQUITY\",\"currency\":\"USD\",\"tickSize\":0.01}"
for i in $(seq 25); do
  order maker-a "a$i" SELL 3 "100.$((i + 10))"
  order maker-b "b$i" SELL 2 "100.$((i + 10))"
  order taker "t$i" BUY 4 101 # fills one order fully and one partly
done
scripts/reconcile.sh
