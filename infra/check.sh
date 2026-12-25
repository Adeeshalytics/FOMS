#!/usr/bin/env bash
# Trades on the deployed system, then runs scripts/reconcile.sh inside its network. Fails if the databases differ.
set -euo pipefail
cd "$(dirname "$0")/.."
output() { terraform -chdir=infra/system output -raw "$1"; }
region=$(output region)
scripts/trade.sh "$(output url)"

task=$(aws ecs run-task --region "$region" --cluster foms --launch-type FARGATE --task-definition foms-reconcile \
  --network-configuration "$(output reconcile_network)" --query 'tasks[0].taskArn' --output text)
aws ecs wait tasks-stopped --region "$region" --cluster foms --tasks "$task"
aws logs get-log-events --region "$region" --log-group-name /foms/reconcile --log-stream-name "task/reconcile/${task##*/}" \
  --start-from-head --query 'events[].message' --output text | tr '\t' '\n'
code=$(aws ecs describe-tasks --region "$region" --cluster foms --tasks "$task" --query 'tasks[0].containers[0].exitCode' --output text)
[ "$code" = 0 ] || { echo "Reconciliation failed (exit code $code)"; exit 1; }
