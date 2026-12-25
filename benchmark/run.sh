#!/usr/bin/env bash
# Seeds a throwaway PostgreSQL, then records submit latency, the plans PostgreSQL really used, and index sizes.
# Usage: benchmark/run.sh <label>     writes benchmark/results/<label>.txt
# Needs Docker and JDK 21. ORDERS sets the seed size (default 2000000). MVN overrides ./mvnw.
set -euo pipefail
cd "$(dirname "$0")/.."
label=${1:?usage: benchmark/run.sh <label>}
orders=${ORDERS:-2000000}
db=foms-benchmark
out=benchmark/results/$label.txt
work=$(mktemp -d)
app=

cleanup() {
  [ -z "$app" ] || kill "$app" 2>/dev/null || true
  docker rm -f "$db" >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT
sql() { docker exec -i "$db" psql -h 127.0.0.1 -U foms -d foms -v ON_ERROR_STOP=1 "$@"; }

"${MVN:-./mvnw}" -q -B -DskipTests package
docker run -d --name "$db" --shm-size=1g -p 127.0.0.1:15432:5432 \
  -e POSTGRES_DB=foms -e POSTGRES_USER=foms -e POSTGRES_PASSWORD=foms postgres:16-alpine \
  -c shared_buffers=1GB -c shared_preload_libraries=auto_explain >/dev/null
until sql -c 'select 1' >/dev/null 2>&1; do sleep 1; done

# Events are written to the outbox but not sent, so this measures the cost to a trade and needs no Kafka.
FOMS_OUTBOX_PUBLISH=false FOMS_DB_URL=jdbc:postgresql://localhost:15432/foms java -Xms512m -Xmx512m -jar target/foms-0.1.0-SNAPSHOT.jar --server.port=18080 >"$work/app.log" 2>&1 &
app=$!
until curl -sf localhost:18080/actuator/health >/dev/null; do kill -0 "$app" || { cat "$work/app.log"; exit 1; }; sleep 1; done
sql -q -v orders="$orders" <benchmark/seed.sql >/dev/null

{
  echo "Seed"
  sql -c "select count(*) as orders, count(*) filter (where status in ('ACCEPTED', 'PARTIALLY_FILLED')) as active,
                 count(*) filter (where i.symbol = 'S1') as busiest_orders,
                 count(*) filter (where i.symbol = 'S1' and status in ('ACCEPTED', 'PARTIALLY_FILLED')) as busiest_active
          from orders o join instruments i on i.id = o.instrument_id"
  echo "Index sizes on orders, after seeding"
  sql -c "select indexrelname as index, pg_size_pretty(pg_relation_size(indexrelid)) as size from pg_stat_user_indexes where relname = 'orders' order by 1"
  echo "Latency, one client over HTTP"
  java benchmark/Latency.java http://localhost:18080
} 2>/dev/null | tee "$out"

# auto_explain logs EXPLAIN (ANALYZE, BUFFERS) for the statements the application itself sends. It adds overhead, so it
# is only switched on after the latency runs.
sql -q -c "alter system set auto_explain.log_analyze = on" -c "alter system set auto_explain.log_buffers = on" \
  -c "alter system set auto_explain.log_min_duration = 0" -c "select pg_reload_conf()" >/dev/null
sleep 1
java benchmark/Latency.java http://localhost:18080 plan 2>/dev/null
docker logs "$db" >"$work/db.log" 2>&1
{
  echo
  echo "Matching query: last plan logged by auto_explain for a submit that fills against one order"
  python3 -I - "$work/db.log" <<'PY'
import re, sys
entries = re.split(r"\n(?=\d{4}-\d\d-\d\d )", open(sys.argv[1]).read())
plans = [e for e in entries if "plan:" in e and "from orders" in e and re.search(r"where [^\n]*\.status in", e)]
print(re.sub(r"^\S+ \S+ \S+ \[\d+\] LOG:\s+", "", plans[-1]).strip() if plans else sys.exit("no matching-query plan found"))
PY
} | tee -a "$out"
