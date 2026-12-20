#!/usr/bin/env bash
set -uo pipefail

delays=(30 60 120 180 240)
tasks=(
  "testClasses"
  "sairoHarnessResolveJars"
  "dependencies --configuration runtimeClasspath"
  "dependencies --configuration testRuntimeClasspath"
)
work="${RUNNER_TEMP:-/tmp}"
publish="${GITHUB_WORKSPACE:-.}/publish"
mkdir -p "$publish" "$HOME/.gradle/init.d"
cp .github/scripts/gradle-harness-mirror.init.gradle "$HOME/.gradle/init.d/gradle-harness-mirror.init.gradle"

mirror_used=false
mirror_stopped=false
budget="${PREPARE_BUDGET_SECONDS:-1200}"
started_at="$(date +%s)"

remaining_seconds() {
  echo $(( budget - ($(date +%s) - started_at) ))
}

fail_prepare_timeout() {
  {
    printf '의존성 준비가 총 시간 상한 %s초를 넘어 환경 실패로 종료했습니다.\n' "$budget"
    printf '시각: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf '미러 사용: %s\n' "$mirror_used"
  } > "$publish/prepare-timeout.txt"
  printf 'ENV_FAILURE_PREPARE_TIMEOUT budget=%s mirror_used=%s (측정 전 외부 저장소 지연, 제품·하네스 결함 아님)\n' "$budget" "$mirror_used"
  tail -n 20 "$work/gradle-prepare-last.log" 2>/dev/null || true
  exit 1
}

registry_failure() {
  grep -Eq "Received status code 429|Too Many Requests|was not found in any of the following sources|Could not (GET|HEAD|resolve)" \
    "$work/gradle-prepare-last.log" "$work/gradle-prepare-last.out" 2>/dev/null
}

use_mirror() {
  if [[ "$mirror_used" == true ]]; then
    return
  fi
  mirror_used=true
  export SAIRO_HARNESS_MAVEN_MIRROR=true
  if [[ -n "${GITHUB_ENV:-}" ]]; then
    printf 'SAIRO_HARNESS_MAVEN_MIRROR=true\n' >> "$GITHUB_ENV"
  fi
  {
    printf '정식 저장소가 HTTP 429를 돌려줘 시험 하네스에서만 공용 Maven Central 미러를 앞에 두었다.\n'
    printf '미러: https://maven-central.storage-download.googleapis.com/maven2/ (계정·키 없음, 읽기 전용)\n'
    printf '시각: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf '정식 저장소 실패 근거 로그 꼬리:\n'
    grep -hE "Received status code 429|Too Many Requests|was not found in any of the following sources|Could not (GET|HEAD|resolve)" \
      "$work/gradle-prepare-last.log" "$work/gradle-prepare-last.out" 2>/dev/null | head -5
  } > "$publish/gradle-mirror-used.txt"
  printf '정식 저장소가 429를 돌려줘 이후 시도부터 공용 Maven Central 미러를 앞에 둡니다.\n'
}

record_mirror_downloads() {
  local out_log="$1"
  local list="$publish/gradle-mirror-downloads.txt"
  grep -oE '^Downloading https://maven-central\.storage-download\.googleapis\.com/maven2/[^ ]+' "$out_log" \
    | sed 's/^Downloading //' | sort -u >> "$list" || true
  if [[ -s "$list" ]]; then
    sort -u "$list" -o "$list"
    grep -E '\.jar$' "$list" | head -400 | xargs -P 6 -I{} bash -c '
      url="$1"
      path="${url#https://maven-central.storage-download.googleapis.com/maven2/}"
      mirror_sum="$(curl -fsS --max-time 20 "${url}.sha1" 2>/dev/null | cut -c1-40)"
      official_sum="$(curl -fsS --max-time 20 "https://repo1.maven.org/maven2/${path}.sha1" 2>/dev/null | cut -c1-40)"
      if [[ -z "$mirror_sum" || -z "$official_sum" ]]; then verdict=UNVERIFIED
      elif [[ "$mirror_sum" == "$official_sum" ]]; then verdict=MATCH
      else verdict=MISMATCH; fi
      printf "%s|%s|%s|%s\n" "$verdict" "$mirror_sum" "$official_sum" "$path"
    ' _ {} > "$publish/gradle-mirror-checksums.txt" 2>/dev/null || true
    printf '미러에서 받은 좌표 %s개를 기록했습니다(검증 요약: %s).\n' "$(wc -l < "$list")" \
      "$(cut -d'|' -f1 "$publish/gradle-mirror-checksums.txt" 2>/dev/null | sort | uniq -c | tr '\n' ' ')"
  fi
}

for task in "${tasks[@]}"; do
  resolved=false
  for attempt in 1 2 3 4 5 6; do
    left="$(remaining_seconds)"
    if (( left <= 0 )); then
      fail_prepare_timeout
    fi
    if [[ "$mirror_used" == true ]]; then
      # shellcheck disable=SC2086
      if timeout --kill-after=30 "$left" bash deploy/scripts/run-ci-gradle.sh $task --no-daemon --info >"$work/gradle-prepare-last.out" 2>"$work/gradle-prepare-last.log"; then
        resolved=true
        record_mirror_downloads "$work/gradle-prepare-last.out"
        break
      fi
      if grep -E "maven-central\.storage-download\.googleapis\.com.*(429|Too Many Requests)|Received status code 429.*maven-central\.storage" "$work/gradle-prepare-last.log" "$work/gradle-prepare-last.out" >/dev/null 2>&1; then
        printf 'MIRROR_429: 미러도 429를 돌려줘 사전 준비를 중단합니다.\n'
        printf 'MIRROR_429\n' >> "$publish/gradle-mirror-used.txt"
        mirror_stopped=true
        break
      fi
    else
      # shellcheck disable=SC2086
      if timeout --kill-after=30 "$left" bash deploy/scripts/run-ci-gradle.sh $task --no-daemon >"$work/gradle-prepare-last.out" 2>"$work/gradle-prepare-last.log"; then
        resolved=true
        break
      fi
      if registry_failure; then
        use_mirror
        continue
      fi
    fi
    if (( attempt == 6 )); then
      break
    fi
    wait_seconds=$(( ${delays[$((attempt - 1))]} + RANDOM % 21 ))
    left="$(remaining_seconds)"
    if (( wait_seconds > left )); then
      wait_seconds=$(( left > 0 ? left : 0 ))
    fi
    printf '의존성 준비 "%s" %s번째 시도가 실패했습니다. %s초 뒤 다시 시도합니다.\n' "$task" "$attempt" "$wait_seconds"
    sleep "$wait_seconds"
  done
  if [[ "$mirror_stopped" == true ]]; then
    tail -n 20 "$work/gradle-prepare-last.log"
    break
  fi
  if [[ "$resolved" != true ]]; then
    printf '의존성 준비 "%s"가 여섯 번 모두 실패했습니다. 측정 단계가 같은 해석을 다시 시도합니다.\n' "$task"
    tail -n 20 "$work/gradle-prepare-last.log"
  else
    printf '의존성 준비 "%s" 완료\n' "$task"
  fi
done
exit 0
