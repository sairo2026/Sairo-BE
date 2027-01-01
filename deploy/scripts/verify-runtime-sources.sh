#!/usr/bin/env bash
set -euo pipefail
deployed_sha=3ac48db9f155ed39c6e2c4f2b3f60a8573c71c6f
runtime_sha="$(git -C runtime-app rev-parse HEAD)"
depth=()
if [[ "$(git rev-parse --is-shallow-repository)" == true ]]; then depth=(--depth=2); fi
for sha in "$deployed_sha" "$runtime_sha"; do
  git cat-file -e "$sha^{commit}" 2>/dev/null || git fetch --no-tags "${depth[@]}" origin "$sha"
done
python3 -B deploy/scripts/compat_runtime.py verify --server "$deployed_sha" --candidate HEAD --runtime "$runtime_sha"
python3 -B deploy/scripts/compat_runtime.py purge --server "$deployed_sha" --candidate HEAD
