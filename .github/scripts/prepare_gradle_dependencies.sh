#!/usr/bin/env bash
set -uo pipefail

delays=(30 60 120 180 240)
tasks=(
  "testClasses"
  "dependencies --configuration runtimeClasspath"
  "dependencies --configuration testRuntimeClasspath"
)

for task in "${tasks[@]}"; do
  resolved=false
  for attempt in 1 2 3 4 5 6; do
    # shellcheck disable=SC2086
    if bash deploy/scripts/run-ci-gradle.sh $task --no-daemon >/dev/null 2>"${RUNNER_TEMP:-/tmp}/gradle-prepare-last.log"; then
      resolved=true
      break
    fi
    if (( attempt == 6 )); then
      break
    fi
    wait_seconds=$(( ${delays[$((attempt - 1))]} + RANDOM % 21 ))
    printf '의존성 준비 "%s" %s번째 시도가 실패했습니다. %s초 뒤 다시 시도합니다.\n' "$task" "$attempt" "$wait_seconds"
    sleep "$wait_seconds"
  done
  if [[ "$resolved" != true ]]; then
    printf '의존성 준비 "%s"가 여섯 번 모두 실패했습니다. 측정 단계가 같은 해석을 다시 시도합니다.\n' "$task"
    tail -n 20 "${RUNNER_TEMP:-/tmp}/gradle-prepare-last.log"
  else
    printf '의존성 준비 "%s" 완료\n' "$task"
  fi
done
exit 0
