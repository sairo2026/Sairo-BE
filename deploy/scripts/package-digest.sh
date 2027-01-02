#!/usr/bin/env bash
set -euo pipefail
[[ "$1" == candidate || "$1" == fallback ]]
jars=(build/libs/*.jar)
[[ "${#jars[@]}" == 1 && -s "${jars[0]}" && ! -L "${jars[0]}" ]]
digest="$(sha256sum -- "${jars[0]}")"
digest="${digest%% *}"
[[ "$digest" =~ ^[0-9a-f]{64}$ ]]
printf '%s=%s\n' "$1" "$digest" >> "${GITHUB_OUTPUT:?}"
