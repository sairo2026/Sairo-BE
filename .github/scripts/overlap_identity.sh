#!/usr/bin/env bash
set -euo pipefail

workdir=$1
output=$2
product_sha=$(tr -d '[:space:]' < "$workdir/.github/scripts/overlap-product-sha")
[[ "$product_sha" =~ ^[0-9a-f]{40}$ ]]

git -C "$workdir" fetch --no-tags --depth=1 origin "$product_sha"
[[ "$(git -C "$workdir" rev-parse --verify 'FETCH_HEAD^{commit}')" == "$product_sha" ]]
git -C "$workdir" diff --exit-code "$product_sha" -- . \
  ':(exclude)src/test/**' ':(exclude).github/workflows/scale-performance.yml' \
  ':(exclude).github/scripts/cold_overlap_database.sh' \
  ':(exclude).github/scripts/overlap_trials.sh' \
  ':(exclude).github/scripts/overlap_identity.sh' \
  ':(exclude).github/scripts/overlap-product-sha' \
  ':(exclude).github/scripts/run-g10-browser-trial.sh' \
  ':(exclude).github/scripts/verify-g10-mixed.py'

execution_sha=$(git -C "$workdir" rev-parse HEAD)
product_tree=$(git -C "$workdir" rev-parse "$product_sha^{tree}")
execution_tree=$(git -C "$workdir" rev-parse 'HEAD^{tree}')
{
  printf 'product_sha|%s\n' "$product_sha"
  printf 'product_tree|%s\n' "$product_tree"
  printf 'execution_sha|%s\n' "$execution_sha"
  printf 'execution_tree|%s\n' "$execution_tree"
} > "$output"
