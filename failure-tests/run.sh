#!/usr/bin/env bash
# Kills one part of the system repeatedly while orders are arriving, then checks that nothing was lost or settled twice.
#
# Usage: failure-tests/run.sh consumer|publisher|kafka|app [random seed]
#   consumer   the settlement service          publisher   a FOMS container that only publishes
#   kafka      the broker                      app         all of FOMS: API and publisher together
# KILLS sets the number of kills (default 10). BUILD=--no-build uses images that already exist.
# In the publisher and app scenarios the critical moment, after events are sent to Kafka and before they are marked as
# published, lasts milliseconds, so random kills miss it. These kills are aimed at it; RANDOM_KILLS=1 turns that off.
# Exit status: 0 pass, 1 fail, 2 inconclusive (no duplicate occurred, so the critical moment was not tested).
set -euo pipefail
cd "$(dirname "$0")/.."
scenario=${1:?usage: failure-tests/run.sh consumer|publisher|kafka|app [random seed]}
seed=${2:-$(date +%s)}
kills=${KILLS:-10}
max_down=4000 # milliseconds
services=(foms settlement kafka)
aim=random
case $scenario in
  consumer) target=settlement ;;
  publisher) target=publisher; aim=aimed; services+=(publisher); export FOMS_OUTBOX_PUBLISH=false ;;
  kafka) target=kafka; max_down=15000 ;; # sometimes longer than the producer's 10 second delivery timeout
  app) target=foms; aim=aimed ;;
  *) echo "unknown scenario: $scenario" >&2; exit 64 ;;
esac
[ -z "${RANDOM_KILLS:-}" ] || aim=random

# A project of its own, so this never touches the data of a normal "docker compose up".
export COMPOSE_PROJECT_NAME=${COMPOSE_PROJECT_NAME:-foms-failure} COMPOSE_FILE=compose.yaml:failure-tests/compose.yaml
out=failure-tests/results/$scenario.txt
work=$(mktemp -d)
load=
cleanup() {
  [ -z "$load" ] || kill -9 "$load" 2>/dev/null || true
  docker compose logs --no-color >failure-tests/last-run.log 2>&1 || true
  docker compose down -v >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

foms() { docker compose exec -T postgres psql -qAtU foms -d foms -c "$1"; }
settled() { docker compose exec -T settlement-postgres psql -qAtU settlement -d settlement -c "select count(*) from settlements"; }
kafka() { docker compose exec -T kafka /opt/kafka/bin/"$1" --bootstrap-server localhost:19092 "${@:2}"; }
messages() { # a topic that was never used does not exist
  if kafka kafka-topics.sh --list | grep -qxF "$1"; then kafka kafka-get-offsets.sh --topic "$1" | awk -F: '{sum += $3} END {print sum}'; else echo 0; fi
}
lag() { kafka kafka-consumer-groups.sh --describe --group settlement 2>/dev/null | awk '$2 == "executions" {sum += $6; found = 1} END {print found ? sum : "unknown"}'; }
random_sleep() { sleep "$(awk -v ms=$(($1 + RANDOM % ($2 - $1))) 'BEGIN {print ms / 1000}')"; }
wait_until() { # description, seconds, command...
  local what=$1 deadline=$((SECONDS + $2)); shift 2
  until "$@"; do [ $SECONDS -lt $deadline ] || { echo "FAIL: timed out waiting until $what"; exit 1; }; sleep 0.2; done
}
# Freezes the publisher at arbitrary moments until PostgreSQL shows a batch that was read but not yet committed.
freeze_in_critical_moment() {
  local attempt
  for attempt in $(seq 200); do
    docker compose pause "$target" >/dev/null 2>&1
    [ "$(foms "select count(*) from pg_stat_activity where state = 'idle in transaction' and query like '%SET published_at%'")" = 0 ] || return 0
    docker compose unpause "$target" >/dev/null 2>&1
    random_sleep 20 220
  done
  echo "FAIL: could not catch the publisher in the middle of a batch"; exit 1
}
progressed() { [ "$(settled)" -gt "$before" ]; }

docker compose down -v >/dev/null 2>&1
docker compose up -d "${BUILD:---build}" --wait "${services[@]}" >"$work/up.log" 2>&1 || { tail -20 "$work/up.log"; exit 1; }
python3 failure-tests/load.py "$work/confirmed" "$seed" >"$work/load.log" 2>&1 &
load=$!
RANDOM=$((seed % 32768))
before=0; wait_until "trades are being settled" 60 progressed

recovery=()
for ((i = 1; i <= kills; i++)); do
  random_sleep 500 4000
  [ $aim = random ] || freeze_in_critical_moment
  docker compose kill "$target" >/dev/null 2>&1 # SIGKILL: no chance to shut down cleanly
  random_sleep 500 "$max_down"
  docker compose start "$target" >/dev/null 2>&1
  started=$SECONDS
  # Let work that was already under way finish, then wait for new settlements. Killing an idle system proves nothing.
  sleep 1; before=$(settled)
  wait_until "settlement continues after kill $i" 180 progressed
  recovery+=($((SECONDS - started)))
  echo "kill $i of $kills: settling again after ${recovery[-1]} s" >&2
done

kill -TERM "$load"
if wait "$load"; then load_ok=1; else load_ok=0; fi
load=
wait_until "every event is published" 120 eval '[ "$(foms "select count(*) from outbox_events where published_at is null")" = 0 ]'
wait_until "every message is consumed" 180 eval '[ "$(lag)" = 0 ]'

failed=0
{
  echo "Scenario $scenario: $target killed $kills times, seed $seed, $aim kills"
  echo "Seconds from restart to new settlements: ${recovery[*]}"
  cat "$work/load.log"
  [ $load_ok = 1 ] || { echo "FAIL  the API gave a wrong answer"; failed=1; }
  sort "$work/confirmed" >"$work/a"
  foms "select client_id, client_order_id, id from orders" | sort >"$work/b"
  if cmp -s "$work/a" "$work/b"; then echo "OK    orders confirmed by the API and stored exactly once: $(wc -l <"$work/a")"
  else echo "FAIL  confirmed orders and stored orders differ"; diff "$work/a" "$work/b" | head -5; failed=1; fi
  scripts/reconcile.sh 1 || failed=1
  dead=$(messages executions.DLT)
  if [ "$dead" = 0 ]; then echo "OK    no dead letters"; else echo "FAIL  $dead dead letters"; failed=1; fi

  repeated=$(($(messages executions) - $(foms "select count(*) from executions")))
  ignored=$(docker compose logs --no-color settlement | grep -c "Already settled, ignored" || true)
  if [ $repeated -lt 0 ]; then echo "FAIL  $((-repeated)) events never reached Kafka"; failed=1; repeated=0; fi
  echo "Messages published more than once: $repeated. Repeated deliveries ignored by settlement: $ignored"
  if [ $failed = 1 ]; then echo "Result: FAIL"
  elif [ $scenario != kafka ] && [ "$ignored" = 0 ]; then echo "Result: INCONCLUSIVE, no kill caused a repeated delivery"; failed=2
  else echo "Result: PASS"; fi
  echo $failed >"$work/status"
} | tee "$out"
exit "$(cat "$work/status")"
