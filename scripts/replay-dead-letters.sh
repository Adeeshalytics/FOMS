#!/usr/bin/env bash
# Sends messages from executions.DLT to executions again, after the cause has been fixed. Each run handles only messages
# it has not replayed before. Replaying a message that was already settled is harmless.
set -euo pipefail
cd "$(dirname "$0")/.."
kafka() { docker compose exec -T kafka /opt/kafka/bin/"$@"; }
messages=$(mktemp); trap 'rm -f "$messages"' EXIT

kafka kafka-console-consumer.sh --bootstrap-server localhost:19092 --topic executions.DLT --group dead-letter-replay --from-beginning \
  --timeout-ms 10000 --property print.key=true --property key.separator=$'\t' 2>/dev/null >"$messages" || true
[ -s "$messages" ] || { echo "No new dead letters"; exit 0; }
kafka kafka-console-producer.sh --bootstrap-server localhost:19092 --topic executions --property parse.key=true --property key.separator=$'\t' <"$messages"
echo "Replayed $(wc -l <"$messages") messages"
