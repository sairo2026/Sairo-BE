#!/usr/bin/env bash
set -euo pipefail

log_file=$(mktemp)
trap 'rm -f -- "${log_file}"' EXIT

if ./gradlew --console=plain "$@" 2>&1 | tee "${log_file}"; then
  exit 0
else
  result=("${PIPESTATUS[@]}")
fi
if [ "${result[1]}" -ne 0 ]; then
  exit "${result[1]}"
fi

if ! grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/[^']+'\. Received status code 429 " "${log_file}"; then
  exit "${result[0]}"
fi

printf '%s\n' 'Maven Central returned HTTP 429. Retrying the same Gradle tasks once after 30 seconds.'
sleep 30
./gradlew --console=plain "$@"
