#!/usr/bin/env bash
# Compares every execution in FOMS with every settlement, using only the two databases. Fails on any difference.
# Run it when no trades are arriving; it waits for events that are still on their way.
# Usage: scripts/reconcile.sh [seconds to wait, default 60]
set -euo pipefail
cd "$(dirname "$0")/.."
# infra/ sets these two variables to reach the databases on AWS.
foms() { ${FOMS_PSQL:-docker compose exec -T postgres psql -U foms -d foms} -qAtc "$1"; }
settlement() { ${SETTLEMENT_PSQL:-docker compose exec -T settlement-postgres psql -U settlement -d settlement} -qAtc "$1"; }

deadline=$((SECONDS + ${1:-60}))
executions=$(foms "select count(*) from executions")
arrived() {
  [ "$(settlement "select count(*) from settlements")" -ge "$executions" ] && [ "$(foms "select count(*) from outbox_events where published_at is null")" = 0 ]
}
until arrived || [ $SECONDS -ge $deadline ]; do sleep 1; done

work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
foms "select e.id, i.symbol, i.currency, b.client_id, s.client_id, e.quantity, e.execution_price, extract(epoch from e.executed_at)
      from executions e join instruments i on i.id = e.instrument_id join orders b on b.id = e.buy_order_id join orders s on s.id = e.sell_order_id" | sort >"$work/executions"
settlement "select execution_id, symbol, currency, buy_client_id, sell_client_id, quantity, price, extract(epoch from executed_at) from settlements" | sort >"$work/settlements"
# What the ledger must contain, worked out here from the FOMS rows and not by the service being checked.
foms "select e.id, l.client, l.type, l.asset, l.amount::numeric(38, 8)
      from executions e join instruments i on i.id = e.instrument_id join orders b on b.id = e.buy_order_id join orders s on s.id = e.sell_order_id,
      lateral (values (b.client_id, 'SECURITY', i.symbol, e.quantity), (s.client_id, 'SECURITY', i.symbol, -e.quantity),
                      (b.client_id, 'CASH', i.currency, -e.quantity * e.execution_price), (s.client_id, 'CASH', i.currency, e.quantity * e.execution_price)) l(client, type, asset, amount)" | sort >"$work/expected-ledger"
settlement "select execution_id, client_id, asset_type, asset, amount from ledger_entries" | sort >"$work/ledger"

failed=0
compare() {
  if diff "$work/$1" "$work/$2" >"$work/diff"; then echo "OK    $3: $(wc -l <"$work/$1")"
  else echo "FAIL  $3: < only in FOMS, > only in settlement"; head -10 "$work/diff"; failed=1; fi
}
compare executions settlements "executions settled exactly once"
compare expected-ledger ledger "ledger entries as expected"
unpublished=$(foms "select count(*) from outbox_events where published_at is null")
if [ "$unpublished" = 0 ]; then echo "OK    outbox is empty"; else echo "FAIL  $unpublished events not published"; failed=1; fi
exit $failed
