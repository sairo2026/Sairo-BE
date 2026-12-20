#!/usr/bin/env bash
set -euo pipefail

workdir=$1
output=$2
product_sha=$(tr -d '[:space:]' < "$workdir/.github/scripts/overlap-product-sha")
[[ "$product_sha" =~ ^[0-9a-f]{40}$ ]]

git -C "$workdir" fetch --no-tags --depth=1 origin "$product_sha"
[[ "$(git -C "$workdir" rev-parse --verify 'FETCH_HEAD^{commit}')" == "$product_sha" ]]
git -C "$workdir" diff --no-renames --exit-code "$product_sha" -- . \
  ':(exclude)src/test/**' ':(exclude).github/workflows/scale-performance.yml' \
  ':(exclude).github/scripts/cold_overlap_database.sh' \
  ':(exclude).github/scripts/cpu_sampler.py' \
  ':(exclude).github/scripts/overlap_trials.sh' \
  ':(exclude).github/scripts/runner_diagnostics.sh' \
  ':(exclude).github/scripts/b5_summary.py' \
  ':(exclude).github/scripts/prepare_gradle_dependencies.sh' \
  ':(exclude).github/scripts/gradle-harness-mirror.init.gradle' \
  ':(exclude).github/scripts/overlap_identity.sh' \
  ':(exclude).github/scripts/overlap-product-sha' \
  ':(exclude).github/scripts/run-g10-browser-trial.sh' \
  ':(exclude).github/scripts/verify-g10-mixed.py'

untracked=$(git -C "$workdir" ls-files --others -- src/main deploy Dockerfile .dockerignore \
  build.gradle settings.gradle gradle.properties gradle gradlew gradlew.bat buildSrc build-logic)
if [[ -n "$untracked" ]]; then
  printf '제품 경로에 Git 형상 밖의 파일이 있습니다.\n%s\n' "$untracked" >&2
  exit 1
fi

execution_sha=$(git -C "$workdir" rev-parse HEAD)
product_tree=$(git -C "$workdir" rev-parse "$product_sha^{tree}")
execution_tree=$(git -C "$workdir" rev-parse 'HEAD^{tree}')
{
  printf 'product_sha|%s\n' "$product_sha"
  printf 'product_tree|%s\n' "$product_tree"
  printf 'execution_sha|%s\n' "$execution_sha"
  printf 'execution_tree|%s\n' "$execution_tree"
} > "$output"
