#!/usr/bin/env bash
set -euo pipefail

if [[ "${GITHUB_ACTIONS:-}" != true || "${RUNNER_OS:-}" != Linux ||
      "${PGHOST:-}" != 127.0.0.1 || ! "${PERF_COLD_DATABASE:-}" =~ ^sairo_trial_[1-9][0-9]*$ ||
      ! "${PERF_CPU_CGROUP:-}" =~ ^/sys/fs/cgroup/sairo-perf-[1-9][0-9]*$ ||
      ! "${PERF_CPU_REDIS_PID:-}" =~ ^[1-9][0-9]*$ ]]; then
  echo '격리된 Linux 혼합 부하 시험에서만 PostgreSQL 냉기를 준비할 수 있습니다.' >&2
  exit 1
fi
[[ "$(docker inspect -f '{{.Config.Image}}' pgcontainer)" == postgres:17.10 ]]
expected_group="0::${PERF_CPU_CGROUP#/sys/fs/cgroup}"
grep -qxF "$expected_group" "/proc/$$/cgroup"
grep -qxF "$expected_group" "/proc/$PERF_CPU_REDIS_PID/cgroup"
[[ "$(cat "$PERF_CPU_CGROUP/cpu.max")" == '200000 100000' ]]

query() {
  psql -XAtq -v ON_ERROR_STOP=1 -d "$PERF_COLD_DATABASE" -c "$1"
}

before="$(query "SELECT extract(epoch FROM pg_postmaster_start_time())")"
old_pid="$(docker inspect -f '{{.State.Pid}}' pgcontainer)"
[[ "$old_pid" =~ ^[1-9][0-9]*$ ]]
grep -qxF "$expected_group" "/proc/$old_pid/cgroup"
docker stop -t 12 pgcontainer >/dev/null
sudo sync
sudo sh -c 'printf "%s\n" 3 > /proc/sys/vm/drop_caches'
docker start pgcontainer >/dev/null
new_pid="$(docker inspect -f '{{.State.Pid}}' pgcontainer)"
[[ "$new_pid" =~ ^[1-9][0-9]*$ && "$new_pid" != "$old_pid" ]]
new_group="$(sed -n 's/^0:://p' "/proc/$new_pid/cgroup")"
if [[ "0::$new_group" != "$expected_group" ]]; then
  [[ "$new_group" == /system.slice/docker-*.scope || "$new_group" == /docker/* ]]
  mapfile -t postgres_processes < <(sudo cat "/sys/fs/cgroup$new_group/cgroup.procs")
  [[ "${#postgres_processes[@]}" -gt 0 ]]
  for pid in "${postgres_processes[@]}"; do
    if [[ -d "/proc/$pid" ]]; then
      printf '%s\n' "$pid" | sudo tee "$PERF_CPU_CGROUP/cgroup.procs" >/dev/null
    fi
  done
fi
grep -qxF "$expected_group" "/proc/$new_pid/cgroup"
grep -qxF "$expected_group" "/proc/$PERF_CPU_REDIS_PID/cgroup"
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
  grep -qxF "$expected_group" "/proc/$pid/cgroup"
done
after="$(query "SELECT extract(epoch FROM pg_postmaster_start_time())")"
awk -v before="$before" -v after="$after" 'BEGIN {exit !(before > 0 && after > before)}'

cached_business_blocks="$(psql -XAtq -v ON_ERROR_STOP=1 -d "$PERF_COLD_DATABASE" <<'SQL'
WITH business_tables AS (
  SELECT oid
  FROM pg_class
  WHERE relnamespace = 'public'::regnamespace
    AND relname IN ('customer', 'customer_exact_search_row', 'property',
                    'property_exact_search_row', 'contract', 'visit_coordination')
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
} > "$PERF_RESULT_DIR/db-cold-window.txt"
[[ "$cached_business_blocks" == 0 ]]

