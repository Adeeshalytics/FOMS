#!/usr/bin/env bash
# Starts the whole system, trades over HTTP, and reconciles both databases. Leaves the system running.
# Usage: scripts/end-to-end.sh     BUILD=--no-build uses images that already exist.
set -euo pipefail
cd "$(dirname "$0")/.."
docker compose up -d "${BUILD:---build}" --wait

scripts/trade.sh
scripts/reconcile.sh
