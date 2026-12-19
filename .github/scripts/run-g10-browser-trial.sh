#!/usr/bin/env bash
set -euo pipefail

if [[ ! "$G10_PROFILE" =~ ^g10-([0-9a-f]{40})-([0-9a-f]{40})-(desktop|pixel7)$ ]]; then
  echo "G10에는 고정 BE 제품·FE SHA와 장치 이름이 필요합니다." >&2
  exit 1
fi
export PERF_G10_PRODUCT_SHA="${BASH_REMATCH[1]}"
export PERF_G10_FRONTEND_SHA="${BASH_REMATCH[2]}"
export PERF_G10_EXECUTION_SHA="$(git rev-parse HEAD)"
export PERF_G10_FRONTEND_PORT=3219
export PERF_G10_DEVICE='Desktop Chrome'
if [[ "${BASH_REMATCH[3]}" == pixel7 ]]; then PERF_G10_DEVICE='Pixel 7'; fi
if [[ "$TRIAL_ORDER" != focus-b || "$USERS" != 99 || "$DIAGNOSTICS" != false ||
      "$PERF_PHASE_COVERAGE" != false || "$CPU_CAP_PERCENT" != 200 ||
      "$PRODUCTION_DB_SETTINGS" != rds-20261217 || "$ITERATIONS" -lt 120 ||
      "$PERF_LARGE_CUSTOMERS" != "$PERF_LARGE_PROPERTIES" ]]; then
  echo "G10 브라우저 보조 시험의 부하·CPU·DB 설정을 확인하세요." >&2
  exit 1
fi
git fetch --no-tags --depth=1 origin "$PERF_G10_PRODUCT_SHA"
git diff --exit-code "$PERF_G10_PRODUCT_SHA" HEAD -- src/main deploy Dockerfile \
  build.gradle settings.gradle gradle.properties gradle

export PERF_G10_DIRECTORY="$(mktemp -d "$RUNNER_TEMP/sairo-g10.XXXXXX")"
frontend="$PERF_G10_DIRECTORY/frontend"
runner="$PERF_G10_DIRECTORY/g10-mixed.cjs"
frontend_pid=""
be_pid=""
cleanup() {
  local previous=$?
  trap - EXIT
  if [[ -n "$frontend_pid" ]]; then kill "$frontend_pid" 2>/dev/null || true; fi
  if [[ -n "$be_pid" ]]; then kill "$be_pid" 2>/dev/null || true; fi
  mkdir -p "$GITHUB_WORKSPACE/publish/g10"
  for file in ready.json start.json load-stopped.json results.json combined-verification.json; do
    if [[ -f "$PERF_G10_DIRECTORY/$file" ]]; then
      cp "$PERF_G10_DIRECTORY/$file" "$GITHUB_WORKSPACE/publish/g10/$file"
    fi
  done
  rm -f -- "$PERF_G10_DIRECTORY/contract.json"
  exit "$previous"
}
trap cleanup EXIT

git init -q "$frontend"
git -C "$frontend" remote add origin https://github.com/sairo2026/Sairo-FE.git
git -C "$frontend" fetch --no-tags --depth=1 origin "$PERF_G10_FRONTEND_SHA"
git -C "$frontend" checkout --quiet --detach "$PERF_G10_FRONTEND_SHA"
driver_sha=e08eaf79036624f96c4f5881334b57e5bd0d4f84
git -C "$frontend" fetch --no-tags --depth=1 origin "$driver_sha"
git -C "$frontend" show "$driver_sha:scripts/release/g10-mixed.cjs" > "$runner"
git -C "$frontend" show "$driver_sha:scripts/release/browser-g10.cjs" > "$PERF_G10_DIRECTORY/browser-g10.cjs"
(
  cd "$frontend"
  npm ci
  npx playwright install --with-deps chromium
)

bash .github/scripts/overlap_trials.sh &
be_pid=$!
until [[ -f "$PERF_G10_DIRECTORY/contract.json" ]]; do
  if ! kill -0 "$be_pid" 2>/dev/null; then
    echo "FE 준비 전에 격리 BE 작업이 끝났습니다." >&2
    wait "$be_pid"
    exit 1
  fi
  sleep 1
done
API_PROXY_TARGET="$(node -p 'require(process.argv[1]).backendOrigin' "$PERF_G10_DIRECTORY/contract.json")"
[[ "$API_PROXY_TARGET" =~ ^http://127\.0\.0\.1:[0-9]+$ ]]
export API_PROXY_TARGET NEXT_PUBLIC_API_MOCKING=disabled NEXT_TELEMETRY_DISABLED=1
(
  cd "$frontend"
  npm run build
)
(
  cd "$frontend"
  exec node node_modules/next/dist/bin/next start --hostname 127.0.0.1 --port "$PERF_G10_FRONTEND_PORT"
) &
frontend_pid=$!
ready=false
for attempt in $(seq 1 45); do
  if curl --fail --silent --max-time 3 "http://127.0.0.1:$PERF_G10_FRONTEND_PORT/login/email" >/dev/null; then
    ready=true
    break
  fi
  sleep 1
done
[[ "$ready" == true ]]

browser_status=0
node "$runner" "$frontend" "$PERF_G10_DIRECTORY/contract.json" "$PERF_G10_DIRECTORY" || browser_status=$?
backend_status=0
wait "$be_pid" || backend_status=$?
be_pid=""
verification_status=0
python3 .github/scripts/verify-g10-mixed.py "$PERF_G10_DIRECTORY" "$GITHUB_WORKSPACE/publish/1-b" \
  > "$PERF_G10_DIRECTORY/combined-verification.json" || verification_status=$?
if (( browser_status || backend_status || verification_status )); then
  echo "혼합 브라우저 보조 시험 미달. 브라우저 $browser_status, BE $backend_status, 중첩 $verification_status" >&2
  exit 1
fi
