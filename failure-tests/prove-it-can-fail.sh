#!/usr/bin/env bash
# Runs the failure tests on two deliberately broken versions. Both must be reported as FAIL, for the expected reason.
# Usage: failure-tests/prove-it-can-fail.sh [random seed]
set -euo pipefail
cd "$(dirname "$0")/.."
seed=${1:-$(date +%s)}
results=$PWD/failure-tests/results

check() { # patch, scenario, line that must be reported
  local copy status=0
  copy=$(mktemp -d)
  git ls-files -z --cached --others --exclude-standard | xargs -0 cp --parents -t "$copy"
  git -C "$copy" apply "failure-tests/broken/$1.patch"
  COMPOSE_PROJECT_NAME=foms-broken-$2 "$copy/failure-tests/run.sh" "$2" "$seed" || status=$?
  cp "$copy/failure-tests/results/$2.txt" "$results/broken-$1.txt"
  rm -rf "$copy"
  if [ $status = 1 ] && grep -q "$3" "$results/broken-$1.txt"; then echo "==> $1 was caught"; else echo "==> $1 was NOT caught"; exit 1; fi
}
check settlement-without-duplicate-check consumer "FAIL  ledger entries as expected"
check publisher-without-confirmation kafka "FAIL  executions settled exactly once"
