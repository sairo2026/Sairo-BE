#!/usr/bin/env bash
set -euo pipefail
local_image="${1:?local image required}"
published="${2:?published image required}"
[[ "$published" =~ @sha256:[0-9a-f]{64}$ ]]
docker pull --quiet "$published" > /dev/null
work="$(mktemp -d)"
containers=()
cleanup() {
  if [[ "${#containers[@]}" -gt 0 ]]; then docker rm "${containers[@]}" > /dev/null 2>&1 || true; fi
  rm -rf -- "$work"
}
trap cleanup EXIT
settings='{{json .Config.Labels}} {{json .Config.Entrypoint}} {{json .Config.Cmd}} {{json .Config.User}} {{json .Config.Env}} {{json .Config.ExposedPorts}} {{json .Config.WorkingDir}} {{.Architecture}} {{.Os}}'
index=0
for image in "$local_image" "$published"; do
  index=$((index + 1))
  docker image inspect -f "$settings" "$image" > "$work/$index.settings"
  container="$(docker create --network none "$image")"
  containers+=("$container")
  mkdir "$work/$index"
  docker cp "$container:/app/app.jar" "$work/$index/app.jar" > /dev/null
  docker cp "$container:/app/runtime-grants" "$work/$index/runtime-grants" > /dev/null
  [[ -s "$work/$index/app.jar" && -s "$work/$index/runtime-grants/split-apply.sh" ]]
done
if ! cmp "$work/1.settings" "$work/2.settings" || ! diff -qr "$work/1" "$work/2"; then
  echo "Published image differs from the rebuilt package" >&2
  exit 1
fi
echo "Published image contains the rebuilt package"
