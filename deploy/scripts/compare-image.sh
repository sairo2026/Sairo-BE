#!/usr/bin/env bash
set -euo pipefail
local_image="${1:?local image required}"
published="${2:?published image required}"
[[ "$published" =~ @sha256:[0-9a-f]{64}$ ]]
here="$(cd "$(dirname "$0")" && pwd)"
docker pull --quiet "$published" > /dev/null
work="$(mktemp -d)"
containers=()
cleanup() {
  if [[ "${#containers[@]}" -gt 0 ]]; then docker rm "${containers[@]}" > /dev/null 2>&1 || true; fi
  rm -rf -- "$work"
}
trap cleanup EXIT
settings='{{json .Config}} {{.Architecture}} {{.Os}}'
index=0
for image in "$local_image" "$published"; do
  index=$((index + 1))
  docker image inspect -f "$settings" "$image" > "$work/$index.settings"
  container="$(docker create --network none "$image")"
  containers+=("$container")
  docker export "$container" | python3 -B "$here/image_files.py" > "$work/$index.files"
  for needed in app/app.jar app/runtime-grants/split-apply.sh; do
    grep -q "^$needed"$'\t' "$work/$index.files"
  done
done
if ! cmp "$work/1.settings" "$work/2.settings" || ! diff "$work/1.files" "$work/2.files"; then
  echo "Published image differs from the rebuilt package" >&2
  exit 1
fi
echo "Published image contains the rebuilt package"
