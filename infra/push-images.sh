#!/usr/bin/env bash
# Builds both images for ARM from the current commit, pushes them to ECR, and prints the tag.
set -euo pipefail
cd "$(dirname "$0")/.."
[ -z "$(git status --porcelain)" ] || { echo "Commit your changes first: the image tag is the commit" >&2; exit 1; }
region=${AWS_REGION:-us-east-1}
tag=$(git rev-parse --short=12 HEAD)
registry=$(aws sts get-caller-identity --query Account --output text).dkr.ecr.$region.amazonaws.com
aws ecr get-login-password --region "$region" | docker login --username AWS --password-stdin "$registry"
docker buildx build --platform linux/arm64 --provenance=false --push -t "$registry/foms:$tag" .
docker buildx build --platform linux/arm64 --provenance=false --push -t "$registry/foms-settlement:$tag" settlement-service
echo "image_tag = \"$tag\""
