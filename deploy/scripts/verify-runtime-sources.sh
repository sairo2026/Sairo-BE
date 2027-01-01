#!/usr/bin/env bash
set -euo pipefail
deployed_sha=cbdd0097a399d8fe2ec36217a56aca17311d6646
runtime_sha="$(git -C runtime-app rev-parse HEAD)"
depth=()
if [[ "$(git rev-parse --is-shallow-repository)" == true ]]; then depth=(--depth=2); fi
for sha in "$deployed_sha" "$runtime_sha"; do
  git cat-file -e "$sha^{commit}" 2>/dev/null || git fetch --no-tags "${depth[@]}" origin "$sha"
done
python3 -B deploy/scripts/compat_runtime.py verify --server "$deployed_sha" --candidate HEAD --runtime "$runtime_sha"
python3 -B deploy/scripts/compat_runtime.py purge --server "$deployed_sha" --candidate HEAD
