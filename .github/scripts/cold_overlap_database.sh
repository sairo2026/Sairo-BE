#!/usr/bin/env bash
set -euo pipefail

if [[ "${GITHUB_ACTIONS:-}" != true || "${RUNNER_OS:-}" != Linux ||
      "${PGHOST:-}" != 127.0.0.1 || ! "${PERF_COLD_DATABASE:-}" =~ ^sairo_trial_[1-9][0-9]*$ ||
      "${PERF_CPU_CGROUP:-}" != /sys/fs/cgroup/sairoperf.slice ||
      ! "${PERF_CPU_REDIS_PID:-}" =~ ^[1-9][0-9]*$ ]]; then
  echo '격리된 Linux 혼합 부하 시험에서만 PostgreSQL 냉기를 준비할 수 있습니다.' >&2
  exit 1
fi
[[ "$(docker inspect -f '{{.Config.Image}}' pgcontainer)" == postgres:17.10 ]]
check_service_group() {
  grep -q '^0::/sairoperf[.]slice/' "/proc/$1/cgroup"
}
grep -qxF '0::/sairoperf.slice/app' "/proc/$$/cgroup"
check_service_group "$PERF_CPU_REDIS_PID"
[[ "$(cat "$PERF_CPU_CGROUP/cpu.max")" == '200000 100000' ]]

query() {
  psql -XAtq -v ON_ERROR_STOP=1 -d "$PERF_COLD_DATABASE" -c "$1"
}

before="$(query "SELECT extract(epoch FROM pg_postmaster_start_time())")"
old_pid="$(docker inspect -f '{{.State.Pid}}' pgcontainer)"
[[ "$old_pid" =~ ^[1-9][0-9]*$ ]]
check_service_group "$old_pid"
docker stop -t 12 pgcontainer >/dev/null
sudo sync
sudo sh -c 'printf "%s\n" 3 > /proc/sys/vm/drop_caches'
docker start pgcontainer >/dev/null
new_pid="$(docker inspect -f '{{.State.Pid}}' pgcontainer)"
[[ "$new_pid" =~ ^[1-9][0-9]*$ && "$new_pid" != "$old_pid" ]]
check_service_group "$new_pid"
check_service_group "$PERF_CPU_REDIS_PID"
[[ "$(cat "$PERF_CPU_CGROUP/cpu.max")" == '200000 100000' ]]
for retry in {1..30}; do
  if pg_isready -q -d "$PERF_COLD_DATABASE"; then
    break
  fi
  sleep 1
done
mapfile -t postgres_processes < <(docker top pgcontainer -eo pid | tail -n +2)
[[ "${#postgres_processes[@]}" -gt 0 ]]
for pid in "${postgres_processes[@]}"; do
  read -r pid <<< "$pid"
  [[ "$pid" =~ ^[1-9][0-9]*$ ]]
  check_service_group "$pid"
done
after="$(query "SELECT extract(epoch FROM pg_postmaster_start_time())")"
awk -v before="$before" -v after="$after" 'BEGIN {exit !(before > 0 && after > before)}'

cached_business_blocks="$(psql -XAtq -v ON_ERROR_STOP=1 -d "$PERF_COLD_DATABASE" <<'SQL'
WITH business_tables AS (
  SELECT oid
  FROM pg_class
  WHERE relnamespace = 'public'::regnamespace
    AND relname IN ('customer', 'customer_exact_search_row', 'customer_exact_phone_pair', 'property',
                    'property_exact_search_row', 'contract', 'visit_coordination',
                    'visit_schedule_item', 'visit_request', 'task', 'notification')
),
business_relations AS (
  SELECT oid FROM business_tables
  UNION ALL
  SELECT indexrelid FROM pg_index WHERE indrelid IN (SELECT oid FROM business_tables)
)
SELECT count(*)
FROM pg_buffercache b
WHERE b.reldatabase = (SELECT oid FROM pg_database WHERE datname = current_database())
  AND b.relfilenode IN (SELECT pg_relation_filenode(oid) FROM business_relations);
SQL
)"
{
  printf 'postmaster_before_epoch|%s\npostmaster_after_epoch|%s\n' "$before" "$after"
  printf 'old_postgres_pid|%s\nnew_postgres_pid|%s\nredis_pid|%s\n' "$old_pid" "$new_pid" "$PERF_CPU_REDIS_PID"
  printf 'cpu_max|%s\ndropped_host_page_cache|true\n' "$(cat "$PERF_CPU_CGROUP/cpu.max")"
  printf 'cached_business_blocks|%s\n' "$cached_business_blocks"
  printf 'effective_io_concurrency|%s\n' "$(query "SHOW effective_io_concurrency")"
} > "$PERF_RESULT_DIR/db-cold-window.txt"
[[ "$cached_business_blocks" == 0 ]]

