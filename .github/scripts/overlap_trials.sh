#!/usr/bin/env bash
set -uo pipefail

HEAD_DIR="$GITHUB_WORKSPACE"
BASE_DIR="$RUNNER_TEMP/base-source"
PUBLISH="$GITHUB_WORKSPACE/publish"
mkdir -p "$PUBLISH"

if [[ "${ENFORCE_OVERLAP_SLO:-false}" == true ]]; then
  MODE="${PERF_MODE:-}" bash "$HEAD_DIR/.github/scripts/check_release_inputs.sh" || exit 1
fi
# The control and the candidate must run the same application for an index-only comparison.
contract_only="${PERF_CONTRACT_ONLY:-false}"
setting_only=false
low_load=false
if [[ "$TRIAL_ORDER" == *u* ]]; then
  [[ "$TRIAL_ORDER" =~ ^[su](,[su])*$ && "$TRIAL_ORDER" == *s* && "$ENFORCE_OVERLAP_SLO" == false \
    && "$DIAGNOSTICS" == false && "$PRODUCTION_DB_SETTINGS" == rds-20261230 ]] || exit 1
  setting_only=true
  if [[ "$USERS" == 10 ]]; then low_load=true; fi
fi
fixture=false
native_diagnostic=false
if [[ "$DIAGNOSTICS" == true && "$PERF_26_OFFICES" == true && ( "$TRIAL_ORDER" == s,t || "$TRIAL_ORDER" == t,s ) ]]; then
  if [[ -f "$HEAD_DIR/src/main/resources/db/migration/V148__index_active_contract_count.sql" ]]; then
    # V148 already installs the count index. Observe both cold copies without
    # synthetic indexes, using exactly the same runtime sources and settings.
    if [[ "$contract_only" == true || "$ENFORCE_OVERLAP_SLO" != false \
        || "$PRODUCTION_DB_SETTINGS" != rds-20261230 || "$CPU_CAP_PERCENT" != 200 \
        || "$DB_LATENCY_US" != 1000 ]]; then
      echo 'A runtime-only diagnostic needs the production profile and no fixture.' >&2
      exit 1
    fi
    native_diagnostic=true
  else
    fixture=true
  fi
fi
if [[ "$contract_only" == true ]]; then
  head="$(git -C "$HEAD_DIR" rev-parse HEAD)" || exit 1
  BASE_SHA="${BASE_SHA:-$head}"
  if [[ "$fixture" != true || "$BASE_SHA" != "$head" || "$PRODUCTION_DB_SETTINGS" != rds-20261230 \
    || "$CPU_CAP_PERCENT" != 200 || "$DB_LATENCY_US" != 1000 || "$ENFORCE_OVERLAP_SLO" != false ]]; then
    echo 'contract-count-26 requires the same SHA, diagnostic s,t or t,s, and the production resource profile.' >&2
    exit 1
  fi
fi
if [[ -z "${BASE_SHA:-}" ]]; then
  git fetch --no-tags --depth=1 origin main || exit 1
  BASE_SHA="$(git rev-parse FETCH_HEAD)"
fi
[[ "$BASE_SHA" =~ ^[0-9a-f]{40}$ ]] || { echo "기준 커밋은 전체 SHA여야 한다: $BASE_SHA" >&2; exit 1; }
export BASE_SHA
export PGHOST=127.0.0.1 PGPORT=5432 PGUSER=postgres PGPASSWORD=""

{
  printf '기준 커밋 %s\n' "$BASE_SHA"
  printf 'CPU %s\n' "$(nproc)"
  lscpu | grep -E '^(Model name|CPU MHz|CPU max MHz|L3 cache|Hypervisor vendor):' || true
  free -m
  psql -X -At -d postgres -c 'select version()'
} > "$PUBLISH/environment.txt"

cat "$RUNNER_TEMP/db-latency.txt" >> "$PUBLISH/environment.txt" 2>/dev/null || true
db_settings="$(psql -X -At -F '|' -v ON_ERROR_STOP=1 -d postgres <<'SQL'
SELECT name, setting FROM pg_settings WHERE name IN (
  'autovacuum_analyze_scale_factor', 'autovacuum_max_workers', 'autovacuum_naptime',
  'autovacuum_vacuum_cost_delay', 'autovacuum_vacuum_cost_limit', 'autovacuum_vacuum_insert_scale_factor',
  'autovacuum_vacuum_scale_factor', 'bgwriter_delay', 'bgwriter_lru_maxpages',
  'checkpoint_completion_target', 'checkpoint_timeout', 'commit_delay', 'default_statistics_target',
  'effective_cache_size', 'effective_io_concurrency', 'full_page_writes', 'hash_mem_multiplier',
  'huge_pages', 'huge_pages_status', 'io_combine_limit', 'jit', 'maintenance_work_mem', 'max_connections',
  'max_parallel_workers', 'max_parallel_workers_per_gather', 'max_wal_size', 'max_worker_processes',
  'min_parallel_index_scan_size', 'min_parallel_table_scan_size', 'min_wal_size', 'parallel_setup_cost',
  'parallel_tuple_cost', 'plan_cache_mode', 'random_page_cost', 'seq_page_cost', 'server_version_num',
  'shared_buffers', 'synchronous_commit', 'temp_buffers', 'track_io_timing', 'wal_buffers',
  'wal_compression', 'work_mem'
) ORDER BY name COLLATE "C";
SQL
)" || exit 1
printf '%s\n' "$db_settings" >> "$PUBLISH/environment.txt"
case "${PRODUCTION_DB_SETTINGS:-false}" in
  true)
    grep -qxF 'effective_cache_size|65536' <<<"$db_settings" &&
      grep -qxF 'max_connections|100' <<<"$db_settings" &&
      grep -qxF 'shared_buffers|32768' <<<"$db_settings" || exit 1
    ;;
  rds-20261230)
    expected='autovacuum_analyze_scale_factor|0.05
autovacuum_max_workers|3
autovacuum_naptime|15
autovacuum_vacuum_cost_delay|2
autovacuum_vacuum_cost_limit|200
autovacuum_vacuum_insert_scale_factor|0.2
autovacuum_vacuum_scale_factor|0.1
bgwriter_delay|200
bgwriter_lru_maxpages|100
checkpoint_completion_target|0.9
checkpoint_timeout|300
commit_delay|0
default_statistics_target|100
effective_cache_size|726767
effective_io_concurrency|1
full_page_writes|on
hash_mem_multiplier|2
huge_pages|on
huge_pages_status|on
io_combine_limit|16
jit|off
maintenance_work_mem|127084
max_connections|200
max_parallel_workers|8
max_parallel_workers_per_gather|2
max_wal_size|4096
max_worker_processes|8
min_parallel_index_scan_size|64
min_parallel_table_scan_size|1024
min_wal_size|192
parallel_setup_cost|1000
parallel_tuple_cost|0.1
plan_cache_mode|auto
random_page_cost|1.1
seq_page_cost|1
server_version_num|170010
shared_buffers|242255
synchronous_commit|on
temp_buffers|1024
track_io_timing|on
wal_buffers|7570
wal_compression|zstd
work_mem|4096'
    if [[ "$db_settings" != "$expected" ]]; then
      diff <(printf '%s\n' "$expected") <(printf '%s\n' "$db_settings") >&2
      echo "운영 PostgreSQL 실측 프로필과 실제 시험 설정이 다릅니다." >&2
      exit 1
    fi
    locale="$(psql -X -At -d postgres -c "SELECT datcollate || ' ' || datctype FROM pg_database WHERE datname = 'sairo'")"
    printf '로케일 %s\n' "$locale" >> "$PUBLISH/environment.txt"
    [[ "$locale" == "en_US.utf8 en_US.utf8" ]] || exit 1
    ;;
esac

if [[ "${ENFORCE_OVERLAP_SLO:-false}" == "true" ]]; then
  if [[ "${PRODUCTION_DB_SETTINGS:-false}" != rds-20261230 || "${CPU_CAP_PERCENT:-0}" != 200 \
    || "${DB_LATENCY_US:-0}" == 0 || "$DIAGNOSTICS" == "true" || ! "$TRIAL_ORDER" =~ ^[st](,[st])*$ ]]; then
    echo "정식 판정은 운영 DB 설정, CPU 200%, DB 왕복 지연, 진단 계측 없음, s와 t 시도만 받는다." >&2
    exit 1
  fi
fi

disk_sectors=""
disk_device=""
db_group=""
set_disk() {
  [[ -n "$disk_sectors" ]] || return 0
  local read_delay="$1" write_delay="$2" limits="$3"
  sudo dmsetup suspend perfdb || return 1
  echo "0 $disk_sectors delay $disk_loop 0 $read_delay $disk_loop 0 $write_delay $disk_loop 0 0" | sudo dmsetup reload perfdb || return 1
  sudo dmsetup resume perfdb || return 1
  [[ -z "$db_group" ]] || echo "$disk_device $limits" | sudo tee "$db_group/io.max" > /dev/null
}
probe_disk() {
  sudo python3 -I "$HEAD_DIR/.github/scripts/disk_probe.py" /dev/mapper/perfdb /srv/perf-db "$db_group" \
    >> "$PUBLISH/environment.txt" && return 0
  echo "디스크 지연이나 상한이 적용되지 않았다" >&2
  tail -3 "$PUBLISH/environment.txt" >&2
  return 1
}
if [[ "${PRODUCTION_DB_SETTINGS:-false}" == rds-20261230 ]]; then
  disk_loop="$(sudo dmsetup deps -o blkdevname perfdb | sed -n 's/.*(\(loop[0-9]*\)).*/\/dev\/\1/p')"
  disk_sectors="$(sudo blockdev --getsz "$disk_loop")"
  disk_device="$(sudo dmsetup info -c --noheadings -o major,minor --separator : perfdb)"
  [[ "$disk_loop" == /dev/loop* && "$disk_sectors" =~ ^[0-9]+$ && "$disk_device" =~ ^[0-9]+:[0-9]+$ ]] || exit 1
  set_disk 2 3 "" && probe_disk && set_disk 0 0 "" || exit 1
fi

psql -X -v ON_ERROR_STOP=1 -d sairo -c 'CREATE EXTENSION IF NOT EXISTS pg_stat_statements'

if [[ "$DIAGNOSTICS" == "true" ]]; then
  psql -X -v ON_ERROR_STOP=1 -d postgres <<'SQL'
ALTER SYSTEM SET auto_explain.log_min_duration = '100ms';
ALTER SYSTEM SET auto_explain.log_analyze = on;
ALTER SYSTEM SET auto_explain.log_buffers = on;
ALTER SYSTEM SET auto_explain.log_timing = on;
ALTER SYSTEM SET auto_explain.log_nested_statements = on;
ALTER SYSTEM SET log_temp_files = '1MB';
ALTER SYSTEM SET track_io_timing = on;
SELECT pg_reload_conf();
SQL
fi

export SPRING_DATASOURCE_USERNAME=postgres SPRING_DATASOURCE_PASSWORD=""
export REDIS_HOST=localhost REDIS_PORT=6379
export PERF_LARGE_PROPERTIES="${PERF_LARGE_PROPERTIES:-200000}"
export PERF_LARGE_CUSTOMERS="${PERF_LARGE_CUSTOMERS:-200000}"
export PERF_MID_OFFICES="${PERF_MID_OFFICES:-10}"
export PERF_MID_PROPERTIES="${PERF_MID_PROPERTIES:-10000}"
export PERF_MID_CUSTOMERS="${PERF_MID_CUSTOMERS:-10000}"
for scale in "$PERF_LARGE_PROPERTIES" "$PERF_LARGE_CUSTOMERS" "$PERF_MID_OFFICES" "$PERF_MID_PROPERTIES" "$PERF_MID_CUSTOMERS"; do
  [[ "$scale" =~ ^(0|[1-9][0-9]*)$ ]] || exit 1
done
expected_general=0
if [[ "${PERF_26_OFFICES:-false}" == true ]]; then
  expected_general=1
  if [[ "$PERF_LARGE_PROPERTIES,$PERF_LARGE_CUSTOMERS,$PERF_MID_OFFICES,$PERF_MID_PROPERTIES,$PERF_MID_CUSTOMERS,$USERS" != "1000000,1000000,24,10000,10000,100" && "$low_load" != true ]]; then
    echo 'distinct-same-read-26 requires large properties/customers 1000000, mid offices 24, mid properties/customers 10000, overlap users 100.' >&2
    exit 1
  fi
fi
export PERF_ITERATIONS="$ITERATIONS" PERF_MIXED_USERS="$USERS" PERF_MIXED_HTTP=true
export PERF_ENFORCE="${ENFORCE_OVERLAP_SLO:-false}" PERF_MIXED_IMPORT=true PERF_IMPORT_ROWS="$IMPORT_ROWS"
if [[ "$low_load" == true ]]; then export PERF_MIXED_IMPORT=false PERF_LOW_LOAD=true; fi
export PERF_OVERLAP_ENFORCE="$PERF_ENFORCE"
if [[ "$PERF_ENFORCE" == true || "$fixture" == true ]]; then
  if [[ "$PERF_26_OFFICES,$USERS,$ITERATIONS,$PERF_MIXED_POST_IMPORT_ACTIONS,$IMPORT_ROWS,$PERF_MIXED_PREVIEW_OFFICES" != "true,100,45,13,10000,4" \
    || "$PERF_PROPERTY_FE_PATHS,$PERF_CURSOR_PATHS,$PERF_IDENTICAL_CUSTOMER_READ,$PERF_COUNT_LIMIT,$PERF_BUSINESS_MIX" != "true,true,true,10000,true" ]]; then
    echo 'Expected 26 offices, 100 accounts, 5800 requests, a 10000-row import, four previews and FE paths.' >&2
    exit 1
  fi
fi
if [[ "$PERF_ENFORCE" == "true" ]]; then
  printf 'Mode: release SLO verification. Any failed candidate trial fails the run. A failed control trial is reported separately.\n' >> "$GITHUB_STEP_SUMMARY"
else
  printf 'Mode: diagnostic measurement. Consult each trial report for failed controls and service targets.\n' >> "$GITHUB_STEP_SUMMARY"
fi
export SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/sairo?options=-c%20statement_timeout=20000'
export SPRING_APPLICATION_JSON='{"sairo":{"launch":{"customer-intake":true}}}'

git fetch --no-tags --depth=1 origin "$BASE_SHA" || exit 1
git worktree add --detach "$BASE_DIR" HEAD || exit 1
HEAD_SHA="$(git -C "$HEAD_DIR" rev-parse HEAD)"
base_tree="$(git -C "$HEAD_DIR" rev-parse --verify "$BASE_SHA:src/main")" || exit 1
head_tree="$(git -C "$HEAD_DIR" rev-parse --verify "$HEAD_SHA:src/main")" || exit 1
if [[ "$PERF_ENFORCE" == true && "$base_tree" == "$head_tree" ]]; then
  echo '정식 판정의 비교 대상은 후보와 src/main이 달라야 한다.' >&2
  exit 1
fi
(cd "$BASE_DIR" && git rm -rq src/main src/test && git checkout "$BASE_SHA" -- src/main src/test \
  && git checkout "$HEAD_SHA" -- src/test/java/com/sairo/be/perf src/test/resources/perf \
  && rm -f src/test/java/com/sairo/be/perf/AssistedImportScaleIntegrationTest.java) || exit 1

if [[ "$native_diagnostic" == true ]]; then
  git -C "$HEAD_DIR" diff --exit-code "$BASE_SHA" "$HEAD_SHA" -- src/main deploy Dockerfile || exit 1
  printf 'Synthetic runtime diagnostic with identical application sources and no index overrides.\n' >> "$GITHUB_STEP_SUMMARY"
fi

# Resolve dependencies before writing the shared seed, so retrying a download cannot replay a trial.
(cd "$BASE_DIR" && bash "$HEAD_DIR/deploy/scripts/run-ci-gradle.sh" testClasses --no-daemon) || exit 1

export PERF_RESULT_DIR="$RUNNER_TEMP/seed-result"
(cd "$BASE_DIR" && ./gradlew perfTest --no-daemon \
  --tests '*ScalePerformanceTest.seed' --tests '*ScalePerformanceTest.finish') || exit 1
psql -X -v ON_ERROR_STOP=1 -d sairo -At -F, > "$PUBLISH/seed-counts.csv" <<'SQL' || exit 1
SELECT kind, office_id, n_props, n_cust,
    (SELECT count(*) FROM property p WHERE p.office_id = s.office_id),
    (SELECT count(*) FROM customer c WHERE c.office_id = s.office_id)
FROM perf_seed_office s ORDER BY kind, office_id;
SQL
large=0
mid=0
general=0
while IFS=, read -r kind office declared_props declared_cust actual_props actual_cust; do
  if [[ "$kind" == LARGE && "$declared_props,$declared_cust,$actual_props,$actual_cust" == "$PERF_LARGE_PROPERTIES,$PERF_LARGE_CUSTOMERS,$PERF_LARGE_PROPERTIES,$PERF_LARGE_CUSTOMERS" ]]; then
    large=$((large + 1))
  elif [[ "$kind" == MID && "$declared_props,$declared_cust,$actual_props,$actual_cust" == "$PERF_MID_PROPERTIES,$PERF_MID_CUSTOMERS,$PERF_MID_PROPERTIES,$PERF_MID_CUSTOMERS" ]]; then
    mid=$((mid + 1))
  elif [[ "$kind" == GENERAL && "$declared_props,$declared_cust,$actual_props,$actual_cust" == "1000,1000,1000,1000" ]]; then
    general=$((general + 1))
  else
    echo "Seed scale mismatch for synthetic office $office" >&2
    exit 1
  fi
done < "$PUBLISH/seed-counts.csv"
if [[ "$large" != 1 || "$mid" != "$PERF_MID_OFFICES" || "$general" != "$expected_general" ]]; then
  echo "Seed office count differs from requested scale" >&2
  exit 1
fi
if (( expected_general )); then
  psql -X -v ON_ERROR_STOP=1 -d sairo --csv > "$PUBLISH/seed-totals.csv" <<'SQL' || exit 1
WITH members AS (
  SELECT s.office_id, count(m.id) AS memberships, count(DISTINCT m.user_id) AS accounts,
         count(*) FILTER (WHERE m.status='APPROVED') AS approved
  FROM perf_seed_office s LEFT JOIN office_membership m ON m.office_id = s.office_id
  GROUP BY s.office_id
)
SELECT (SELECT count(*) FROM office) AS offices,
       (SELECT count(*) FROM app_user) AS accounts,
       (SELECT count(*) FROM office_membership) AS memberships,
       (SELECT count(DISTINCT user_id) FROM office_membership) AS distinct_members,
       (SELECT count(*) FROM members WHERE memberships=6 AND accounts=6 AND approved=6) AS full_offices,
       (SELECT count(*) FROM customer) AS customers,
       (SELECT count(*) FROM property) AS properties;
SQL
  if [[ "$(tail -n 1 "$PUBLISH/seed-totals.csv")" != '26,156,156,156,26,1241000,1241000' ]]; then
    echo 'Actual seed totals differ from the 26-office profile' >&2
    exit 1
  fi
fi
customer_layout() {
  psql -X -d sairo <<'SQL' || true
\echo '## customer 통계'
SELECT relpages, reltuples::bigint, pg_size_pretty(pg_relation_size('public.customer')) FROM pg_class WHERE oid = 'public.customer'::regclass;
SELECT n_live_tup, n_dead_tup, n_tup_ins, n_tup_upd, n_tup_hot_upd, n_tup_del, last_vacuum, last_autovacuum FROM pg_stat_user_tables WHERE relid = 'public.customer'::regclass;
\echo '## live 행이 있는 블록'
SELECT min(b) AS first_live_block, max(b) AS last_live_block, count(DISTINCT b) AS live_blocks, count(*) AS live_rows FROM (SELECT (ctid::text::point)[0]::bigint AS b FROM public.customer) t;
\echo '## 사무소별 live 블록 범위'
SELECT office_id, count(*) AS live_rows, min((ctid::text::point)[0])::bigint AS first_block, max((ctid::text::point)[0])::bigint AS last_block FROM public.customer GROUP BY office_id ORDER BY count(*) DESC LIMIT 3;
\echo '## pgstattuple'
CREATE EXTENSION IF NOT EXISTS pgstattuple;
SELECT table_len, tuple_count, dead_tuple_count, dead_tuple_len, free_space, free_percent FROM pgstattuple('public.customer');
DROP EXTENSION IF EXISTS pgstattuple;
SQL
}
customer_layout > "$PUBLISH/customer-layout-before-vacuum.txt" 2>&1
if [[ "${VACUUM_TEMPLATE:-true}" == "true" ]]; then
  psql -X -v ON_ERROR_STOP=1 -d sairo -c 'VACUUM (ANALYZE)'
fi
customer_layout > "$PUBLISH/customer-layout.txt" 2>&1

index_definitions() {
  psql -X -At -v ON_ERROR_STOP=1 -d "$1" -f "$HEAD_DIR/src/test/resources/perf/index-definitions.sql"
}
index_definitions sairo > "$PUBLISH/indexes-base.txt" || exit 1
cp "$PUBLISH/indexes-base.txt" "$PUBLISH/indexes-head.txt"

probe_new_migrations() {
  local base_dir="$BASE_DIR/src/main/resources/db/migration" head_dir="$HEAD_DIR/src/main/resources/db/migration"
  local out="$PUBLISH/migration-probe.txt"
  local -a fresh write_tables=(customer contract property)
  mapfile -t fresh < <(comm -13 <(ls "$base_dir" | sort) <(ls "$head_dir" | sort) | sort -V)
  (( ${#fresh[@]} )) || return 0
  if ! psql -X -v ON_ERROR_STOP=1 -d postgres -c "CREATE DATABASE sairo_migration_probe TEMPLATE sairo"; then
    printf '# 신규 migration 단독 적용 실측\n\n- 실측 DB를 만들지 못했다\n' > "$out"
    cat "$out" >> "$GITHUB_STEP_SUMMARY" || true
    return 1
  fi
  local probe_failed=0
  {
    printf '# 신규 migration 단독 적용 실측\n\n'
    printf -- '- 대상: %s\n' "${fresh[*]}"
    printf -- '- 방식: 시드 DB 복사본, 파일마다 별도 트랜잭션(psql -1), 단건 쓰기 동시 측정\n'
    printf -- '- CPU 상한: %s%% (0은 제한 없음)\n' "$cpu_cap"
    psql -X -At -d sairo_migration_probe -c "SELECT '- 적용 전 customer ' || count(*) || '행, 크기 ' || pg_size_pretty(pg_total_relation_size('public.customer')) FROM public.customer"
    psql -X -At -d sairo_migration_probe -c "SELECT '- 적용 전 customer_demand_condition ' || (SELECT count(*) FROM public.customer_demand_condition) || '행, property_owner_occupant ' || (SELECT count(*) FROM public.property_owner_occupant) || '행'"
    psql -X -At -d sairo_migration_probe -c "SELECT '- 적용 전 property ' || count(*) || '행, 크기 ' || pg_size_pretty(pg_total_relation_size('public.property')) FROM public.property"
  } > "$out"
  psql -X -d sairo_migration_probe -c CHECKPOINT >/dev/null
  local lsn started finished blocked_ms
  lsn="$(psql -X -At -d sairo_migration_probe -c 'SELECT pg_current_wal_lsn()')"
  rm -f "$RUNNER_TEMP/migration-probe-blocked.txt"
  started="$(date +%s%3N)"
  (
    sleep 1
    local t0 t1
    t0="$(date +%s%3N)"
    local row
    if row="$(psql -X -At -v ON_ERROR_STOP=1 -d sairo_migration_probe -c "SELECT id FROM public.customer ORDER BY id LIMIT 1")" \
      && [[ "$row" =~ ^[0-9]+$ ]]; then
      t1="$(date +%s%3N)"
      printf '%s\n' "$((t1 - t0))" > "$RUNNER_TEMP/migration-probe-blocked.txt"
    fi
  ) &
  local reader=$!
  local done_flag="$RUNNER_TEMP/migration-probe-done"
  local -a writers=()
  rm -f "$done_flag" "$RUNNER_TEMP"/migration-probe-write-*.txt "$RUNNER_TEMP"/migration-probe-error-*.txt
  local table field migration
  for table in "${write_tables[@]}"; do
    (
      field=updated_at
      if [[ "$table" == property ]]; then
        field=name
      fi
      sleep 0.2
      while [[ ! -f "$done_flag" ]]; do
        t0="$(date +%s%3N)"
        if psql -X -q -v ON_ERROR_STOP=1 -d sairo_migration_probe -c "UPDATE public.$table SET $field = $field WHERE id = (SELECT min(id) FROM public.$table)" >/dev/null 2>&1; then
          printf '%s\n' "$(( $(date +%s%3N) - t0 ))" >> "$RUNNER_TEMP/migration-probe-write-$table.txt"
        else
          printf '%s\n' "$(( $(date +%s%3N) - t0 ))" >> "$RUNNER_TEMP/migration-probe-error-$table.txt"
        fi
        sleep 0.1
      done
    ) &
    writers+=("$!")
  done
  if (
    for migration in "${fresh[@]}"; do
      printf '적용 %s\n' "$migration"
      { printf '\\timing on\n'; cat "$head_dir/$migration"; } |
        psql -X -v ON_ERROR_STOP=1 -1 -d sairo_migration_probe -f - || exit 1
    done
  ) > "$RUNNER_TEMP/migration-probe.log" 2>&1; then
    finished="$(date +%s%3N)"
    touch "$done_flag"
    index_definitions sairo_migration_probe > "$PUBLISH/indexes-head.txt" || probe_failed=1
    wait "$reader" "${writers[@]}" || true
    blocked_ms="$(cat "$RUNNER_TEMP/migration-probe-blocked.txt" 2>/dev/null || echo '?')"
    {
      printf -- '- 전체 적용 소요: %s ms\n' "$((finished - started))"
      printf -- '- 적용 시작 1초 뒤 시작한 customer 단건 읽기의 대기 포함 소요: %s ms\n' "$blocked_ms"
      for table in "${write_tables[@]}"; do
        sort -n "$RUNNER_TEMP/migration-probe-write-$table.txt" 2>/dev/null | awk -v t="$table" '{ v[NR] = $1 } END { if (NR) printf "- 적용 중 0.1초 간격 %s 단건 수정 %d회, 최대 대기 포함 소요 %d ms, 중앙값 %d ms\n", t, NR, v[NR], v[int((NR + 1) / 2)]; else printf "- 적용 중 %s 단건 수정 표본 없음\n", t }'
        if [[ ! -s "$RUNNER_TEMP/migration-probe-write-$table.txt" ]]; then
          probe_failed=1
        fi
        if [[ -s "$RUNNER_TEMP/migration-probe-error-$table.txt" ]]; then
          printf -- '- 적용 중 %s 단건 수정 실패 %d회\n' "$table" "$(wc -l < "$RUNNER_TEMP/migration-probe-error-$table.txt")"
          probe_failed=1
        fi
      done
      if [[ "$blocked_ms" == "?" ]]; then
        printf -- '- customer 단건 읽기 표본 없음\n'
        probe_failed=1
      fi
      psql -X -At -d sairo_migration_probe -c "SELECT '- WAL 생성: ' || pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), '$lsn'))"
      psql -X -At -d sairo_migration_probe -c "SELECT '- 적용 후 customer 크기 ' || pg_size_pretty(pg_total_relation_size('public.customer')) || ', 관계 없음 ' || count(*) FILTER (WHERE NOT has_role_relation) || '행' FROM public.customer"
      printf '\n## 문장별 소요\n\n```\n'
      grep -E '^(적용 |Time:|ALTER|UPDATE|CREATE|REVOKE|ANALYZE|COMMENT)' "$RUNNER_TEMP/migration-probe.log"
      printf '```\n'
    } >> "$out"
  else
    touch "$done_flag"
    wait "$reader" "${writers[@]}" || true
    { printf -- '- 적용 실패\n\n```\n'; tail -20 "$RUNNER_TEMP/migration-probe.log"; printf '```\n'; } >> "$out"
    probe_failed=1
  fi
  psql -X -d postgres -c "DROP DATABASE sairo_migration_probe" >/dev/null || true
  if (( probe_failed )); then
    printf -- '- 판정: 실패(적용 실패 또는 표본 누락·오류)\n' >> "$out"
  fi
  cat "$out" >> "$GITHUB_STEP_SUMMARY" || true
  return "$probe_failed"
}
IFS=',' read -ra ORDER <<< "$TRIAL_ORDER"
has_base=0
has_head=0
for variant in "${ORDER[@]}"; do
  case "$variant" in
    a | c | e | f | g | w | s | u) has_base=1 ;;
    *) has_head=1 ;;
  esac
done
if [[ "$setting_only" != true ]] && (( ! has_base || ! has_head )); then
  printf '시도 순서에 기준 제품과 후보 제품이 모두 있어야 한다: %s\n' "$TRIAL_ORDER" >&2
  exit 1
fi
# V136 already creates the property name indexes. Only the diagnostic candidate
# receives additional indexes, built on a disposable, unmeasured V145 copy.
if [[ "$fixture" == true ]]; then
  [[ "$PGHOST" == 127.0.0.1 && "$PERF_ENFORCE" == false ]] || exit 1
  diff -qr "$BASE_DIR/src/main/resources/db/migration" "$HEAD_DIR/src/main/resources/db/migration" || exit 1
  printf 'Diagnostic V145. Only t includes synthetic read indexes. Contract only: %s\n' "$contract_only" >> "$GITHUB_STEP_SUMMARY"
  psql -X -v ON_ERROR_STOP=1 -d postgres -c 'CREATE DATABASE perf_read_template TEMPLATE sairo' || exit 1
  psql -X -v ON_ERROR_STOP=1 -v isolated_perf=1 -v contract_only="$contract_only" -d perf_read_template \
    -f "$HEAD_DIR/tools/perf/build-read-fixture.sql" > "$PUBLISH/read-fixture.txt" || exit 1
  index_definitions perf_read_template > "$PUBLISH/indexes-fixture.txt" || exit 1
  {
    cat "$PUBLISH/indexes-base.txt"
    cat <<'SQL'
ix_contract_active_office_count|true|true|CREATE INDEX ix_contract_active_office_count ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)
SQL
    if [[ "$contract_only" != true ]]; then
      cat <<'SQL'
ix_customer_party_name_cover|true|true|CREATE INDEX ix_customer_party_name_cover ON public.customer USING btree (id, office_id) INCLUDE (name)
ix_property_current_party_cover|true|true|CREATE INDEX ix_property_current_party_cover ON public.property_owner_occupant USING btree (property_id, role, start_date) INCLUDE (id, office_id, customer_id, end_date)
ix_customer_preview_name_cover|true|true|CREATE INDEX ix_customer_preview_name_cover ON public.customer USING btree (office_id, lower(regexp_replace((name)::text, '\s+'::text, ''::text, 'g'::text)), id) INCLUDE (phone, secondary_phone, name) WHERE (deleted_at IS NULL)
ix_property_home_scope|true|true|CREATE INDEX ix_property_home_scope ON public.property USING btree (office_id, id) INCLUDE (name, address)
ix_visit_home_scheduled_scope|true|true|CREATE INDEX ix_visit_home_scheduled_scope ON public.visit_coordination USING btree (office_id, id) INCLUDE (customer_id, manager_membership_id) WHERE ((status)::text <> 'CANCELLED'::text)
SQL
    fi
  } | LC_ALL=C sort -t'|' -k1,1 | cmp - "$PUBLISH/indexes-fixture.txt" || exit 1
fi
for i in "${!ORDER[@]}"; do
  template=sairo
  if [[ "$fixture" == true && "${ORDER[$i]}" == t ]]; then
    template=perf_read_template
  fi
  psql -X -v ON_ERROR_STOP=1 -d postgres -c "CREATE DATABASE sairo_trial_$((i + 1)) TEMPLATE $template" || exit 1
done
if [[ "$fixture" == true ]]; then
  psql -X -v ON_ERROR_STOP=1 -d postgres -c 'DROP DATABASE perf_read_template' || exit 1
fi

cap_root=""
app_group=""
cpu_cap="${CPU_CAP_PERCENT:-0}"
if [[ ! "$cpu_cap" =~ ^(0|[1-9][0-9]{0,2})$ ]]; then
  echo "잘못된 CPU 상한: $cpu_cap" >&2
  exit 1
fi
if (( cpu_cap > 0 )); then
  source "$HEAD_DIR/.github/scripts/move_processes.sh"
  cap_root="/sys/fs/cgroup/sairo-perf-$$"
  app_group="$cap_root/app"
  db_group="$cap_root/db"
  sudo mkdir "$cap_root" || exit 1
  echo '+cpu +memory +io' | sudo tee /sys/fs/cgroup/cgroup.subtree_control "$cap_root/cgroup.subtree_control" >/dev/null || exit 1
  sudo mkdir "$app_group" "$db_group" || exit 1
  quota="$((cpu_cap * 1000)) 100000"
  for group in "$app_group" "$db_group"; do
    echo "$quota" | sudo tee "$group/cpu.max" >/dev/null || exit 1
    [[ "$(cat "$group/cpu.max")" == "$quota" ]] || exit 1
  done
  readarray -t containers < <(docker ps --format '{{.ID}}')
  postgres_pid="$(docker inspect -f '{{.State.Pid}}' pgcontainer)"
  redis_pid=""
  for container in "${containers[@]}"; do
    if [[ "$(docker inspect -f '{{.Config.Image}}' "$container")" == redis:* ]]; then
      redis_pid="$(docker inspect -f '{{.State.Pid}}' "$container")"
    fi
  done
  [[ "$postgres_pid" =~ ^[1-9][0-9]*$ && "$redis_pid" =~ ^[1-9][0-9]*$ ]] || exit 1
  for pid in "$postgres_pid" "$redis_pid"; do
    target="$app_group"
    if [[ "$pid" == "$postgres_pid" ]]; then target="$db_group"; fi
    group="$(sed -n 's/^0:://p' "/proc/$pid/cgroup")"
    [[ -n "$group" && "$group" != / ]] || exit 1
    move_processes "/sys/fs/cgroup${group}" "$target" "PID $pid" "$PUBLISH/environment.txt" || exit 1
    grep -qxF "0::${target#/sys/fs/cgroup}" "/proc/$pid/cgroup" || exit 1
  done
  echo "$$" | sudo tee "$app_group/cgroup.procs" >/dev/null || exit 1
  grep -qxF "0::${app_group#/sys/fs/cgroup}" "/proc/$$/cgroup" || exit 1
  printf 'CPU 상한 앱·Redis %s%%, PostgreSQL %s%% (각 cgroup cpu.max %s, PG PID %s, Redis PID %s)\n' \
    "$cpu_cap" "$cpu_cap" "$quota" "$postgres_pid" "$redis_pid" >> "$PUBLISH/environment.txt"
  if [[ "$PRODUCTION_DB_SETTINGS" == rds-20261230 ]]; then
    memory_max=$((242255 * 32768 - 1060 * 2097152))
    echo "$memory_max" | sudo tee "$db_group/memory.max" > /dev/null || exit 1
    echo 0 | sudo tee "$db_group/memory.swap.max" > /dev/null || exit 1
    psql -X -v ON_ERROR_STOP=1 -d postgres -c CHECKPOINT > /dev/null || exit 1
    sudo sh -c 'sync; echo 3 > /proc/sys/vm/drop_caches' || exit 1
    set_disk 2 3 "rbps=78750000 wbps=78750000 riops=3000 wiops=3000" || exit 1
    grep -qxF "$disk_device rbps=78750000 wbps=78750000 riops=3000 wiops=3000" "$db_group/io.max" || exit 1
    probe_disk || exit 1
    {
      printf 'PostgreSQL 메모리 %s바이트 + 큰 페이지 %s바이트 = 운영 인스턴스 메모리 %s바이트\n' \
        "$(cat "$db_group/memory.max")" "$((1060 * 2097152))" "$((242255 * 32768))"
      printf 'PostgreSQL 디스크 지연 설정 읽기 2ms, 쓰기 3ms, %s\n' "$(cat "$db_group/io.max")"
      free -m
      df -h /srv/perf-db /
    } >> "$PUBLISH/environment.txt"
  fi
fi
source "$HEAD_DIR/.github/scripts/settle_trial.sh"
printf 'enforce=%s\norder=%s\n' "$PERF_ENFORCE" "$TRIAL_ORDER" > "$PUBLISH/trial-plan.txt" || exit 1
status=0
if [[ "$setting_only" != true ]]; then probe_new_migrations || status=1; fi
index=0
for variant in "${ORDER[@]}"; do
  index=$((index + 1))
  trial_status=0
  tweak=""
  case "$variant" in
    e) tweak="fastupdate = off" ;;
    f | h) tweak="gin_pending_list_limit = 256" ;;
    g) tweak="gin_pending_list_limit = 64" ;;
  esac
  export PERF_IMPORT_DELAY_MS=3000
  control=false
  unset PERF_IMPORT_WAIT_SECONDS
  if release_control "$variant" "$PERF_ENFORCE" "$base_tree" "$head_tree"; then
    control=true
    export PERF_IMPORT_WAIT_SECONDS=600
  fi
  if [[ "$setting_only" == true ]]; then export PERF_IMPORT_WAIT_SECONDS=600; fi
  if [[ "$variant" == "w" || "$variant" == "x" ]]; then
    export PERF_IMPORT_DELAY_MS=30000
  fi
  if [[ "$variant" == "a" || "$variant" == "c" || "$variant" == "e" || "$variant" == "f" || "$variant" == "g" || "$variant" == "w" || "$variant" == "s" || "$variant" == "u" ]]; then
    dir="$BASE_DIR"
    sha="$BASE_SHA"
  else
    dir="$HEAD_DIR"
    sha="$(git -C "$HEAD_DIR" rev-parse HEAD)"
  fi
  export PERF_IMPORT_RECORDER=false
  if [[ "$variant" == "c" || "$variant" == "d" ]]; then
    export PERF_IMPORT_RECORDER=true
  fi
  result="$PUBLISH/${index}-${variant}"
  mkdir "$result" || exit 1
  printf '%s\n' "$sha" > "$result/sha.txt"
  unset PERF_EXPECTED_INDEXES
  if [[ "$variant" =~ ^[stu]$ ]]; then
    [[ "$PGHOST" == 127.0.0.1 ]] || exit 1
    trial_db="sairo_trial_${index}"
    psql -X -v ON_ERROR_STOP=1 -v isolated_perf=1 -d "$trial_db" \
      -f "$HEAD_DIR/tools/perf/prepare-v128-list-index-fixture.sql" \
      -f "$HEAD_DIR/deploy/db-runtime/apply-v128.sql" > "$result/runtime-grants.txt" || exit 1
    psql -X -v ON_ERROR_STOP=1 -d "$trial_db" \
      -f "$HEAD_DIR/src/test/resources/perf/launch-guard.sql" > /dev/null || exit 1
    export PERF_EXPECTED_INDEXES="$PUBLISH/indexes-head.txt"
    if [[ "$variant" =~ ^[su]$ ]]; then
      export PERF_EXPECTED_INDEXES="$PUBLISH/indexes-base.txt"
    elif [[ "$fixture" == true ]]; then
      export PERF_EXPECTED_INDEXES="$PUBLISH/indexes-fixture.txt"
    fi
    [[ -s "$PERF_EXPECTED_INDEXES" ]] || exit 1
  fi
  if [[ "$variant" == "p" ]]; then
    # Only this disposable clone gets the candidate property name indexes.
    [[ "$dir" == "$HEAD_DIR" && "$PGHOST" == 127.0.0.1 ]] || exit 1
    psql -X -v ON_ERROR_STOP=1 -v isolated_perf=1 -d "sairo_trial_${index}" \
      -f "$HEAD_DIR/tools/perf/build-property-name.sql" > "$result/property-name-index.txt" || exit 1
    # The default contract total only needs office_id. Measure a compact
    # deduplicated partial index on this verified synthetic clone.
    psql -X -v ON_ERROR_STOP=1 -d "sairo_trial_${index}" > "$result/contract-count-index.txt" <<'SQL' || exit 1
DO $$
BEGIN
  IF current_database() !~ '^sairo_trial_[0-9]+$'
      OR NOT EXISTS (SELECT 1 FROM public.perf_seed_office)
      OR EXISTS (SELECT 1 FROM public.office o
                 WHERE o.real_estate_license_number IS NULL OR o.real_estate_license_number NOT LIKE 'PERF-%'
                    OR NOT EXISTS (SELECT 1 FROM public.perf_seed_office f WHERE f.office_id = o.id)) THEN
    RAISE EXCEPTION 'Expected a disposable performance trial';
  END IF;
END $$;
CREATE INDEX CONCURRENTLY perf_contract_active_office_count
  ON public.contract (office_id) WHERE duplicate_excluded_at IS NULL;
SELECT pg_get_indexdef(indexrelid), indisvalid, indisready, pg_relation_size(indexrelid)
FROM pg_index WHERE indexrelid = 'public.perf_contract_active_office_count'::regclass;
SQL
  fi
  export PERF_RESULT_DIR="$result"
  export PERF_CUSTOMER_SLICE=false
  export PERF_CUSTOMER_POST_READ=false
  if [[ "$dir" == "$HEAD_DIR" || "${PERF_IDENTICAL_CUSTOMER_READ:-false}" == "true" ]]; then
    export PERF_CUSTOMER_SLICE=true
    if [[ "${PERF_MIXED_POST_IMPORT_ACTIONS:-0}" != "0" ]]; then
      export PERF_CUSTOMER_POST_READ=true
    fi
  fi
  export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:5432/sairo_trial_${index}?options=-c%20statement_timeout=20000"
  unset PERF_MAX_HEAP PERF_PRODUCTION_RUNTIME
  if [[ "$variant" =~ ^[stu]$ ]]; then
    SPRING_DATASOURCE_URL+="&sslmode=require"
    if [[ "$setting_only" == true ]]; then
      SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:5432/sairo_trial_${index}?sslmode=require&logServerErrorDetail=false"
      if [[ "$variant" == u ]]; then SPRING_DATASOURCE_URL+="&prepareThreshold=0"; fi
      printf '%s\n' "$SPRING_DATASOURCE_URL" > "$result/datasource-url.txt"
      SPRING_DATASOURCE_URL+="&options=-c%20statement_timeout=20000"
    fi
    export PERF_MAX_HEAP=640m PERF_PRODUCTION_RUNTIME=true
  fi
  if [[ "$variant" == "i" ]]; then
    # This index exists only on the isolated synthetic trial database.
    psql -X -v ON_ERROR_STOP=1 -d "sairo_trial_${index}" <<'SQL' > "${result}/candidate-index.txt" || exit 1
CREATE INDEX perf_customer_visible_count_cover ON customer (office_id, id)
  INCLUDE (name, phone, secondary_phone) WHERE deleted_at IS NULL;
ANALYZE customer;
SELECT pg_size_pretty(pg_relation_size('perf_customer_visible_count_cover'));
SQL
  fi
  export SPRING_APPLICATION_JSON
  prefix_budget=""
  if [[ "$variant" == "n" ]]; then
    prefix_budget=',"customer":{"keyword-prefix-budget":0}'
  fi
  if [[ "$variant" =~ ^[stu]$ ]]; then
    prefix_budget+=',"privacy":{"subprocessing-consent":{"enabled":true,"customer-email-gate":true,"launch-guard":true,"post-grace-policy":"RESTRICT_NEW_CUSTOMER_DATA_WRITES","grace-ends-on":"2026-01-01","effective-on":"2026-01-01"}}'
  fi
  printf -v SPRING_APPLICATION_JSON '{"sairo":{"launch":{"customer-intake":true}%s},"spring":{"data":{"redis":{"database":%d}}}}' "$prefix_budget" "$index"
  export PERF_PGSS=false
  export PERF_JVM_ARGS="-XX:+ExitOnOutOfMemoryError"
  if [[ "$DIAGNOSTICS" == "true" ]]; then
    export PERF_PGSS=true
    export PERF_JVM_ARGS+=" -XX:StartFlightRecording=filename=$result/profile.jfr,settings=profile,dumponexit=true -Xlog:gc:file=$result/gc.log:time,uptime"
    psql -X -d "sairo_trial_${index}" -c 'CREATE EXTENSION IF NOT EXISTS pg_stat_statements' > /dev/null
  fi
  if [[ -n "$tweak" ]]; then
    for index_name in ix_customer_name_trgm ix_customer_phone_trgm ix_customer_phone_digits_trgm \
      ix_customer_secondary_phone_digits_trgm ix_customer_phone_digit_pairs \
      ix_customer_secondary_phone_digit_pairs ix_property_name_trgm ix_property_address_trgm; do
      psql -X -v ON_ERROR_STOP=1 -d "sairo_trial_${index}" -c "ALTER INDEX $index_name SET ($tweak)"
    done
  fi
  if [[ "$DIAGNOSTICS" == "true" ]]; then
    psql -X -v ON_ERROR_STOP=1 -d "sairo_trial_$index" -c 'CREATE EXTENSION IF NOT EXISTS pageinspect' > /dev/null || exit 1
    (
      while true; do
        psql -X -At -F, -v ON_ERROR_STOP=1 -d "sairo_trial_$index" -c "
          SELECT (extract(epoch FROM clock_timestamp()) * 1000)::bigint,
                 info.n_pending_pages, info.n_pending_tuples
          FROM gin_metapage_info(get_raw_page('ix_customer_name_trgm', 0)) AS info" \
          >> "$result/gin-pending.csv" 2>> "$result/gin-pending-error.txt" || exit 1
        sleep 1
      done
    ) &
    pending_sampler=$!
  fi
  python3 "$HEAD_DIR/.github/scripts/cpu_sampler.py" "$result/cpu.csv" &
  sampler=$!
  pressure=""
  if [[ -n "$cap_root" ]]; then
    python3 "$HEAD_DIR/.github/scripts/pressure_sampler.py" "$app_group" "$db_group" "$disk_device" "$result/pressure.csv" 2> "$result/pressure-error.txt" &
    pressure=$!
  fi
  connections=""
  if [[ "$setting_only" == true ]]; then
    PGAPPNAME=perf-connections psql -X -q -At -F, -d postgres > "$result/connections.csv" 2> "$result/connections-error.txt" < <(
      while true; do
        printf "SELECT (extract(epoch FROM clock_timestamp())*1000)::bigint, count(*), count(*) FILTER (WHERE state='active'), count(*) FILTER (WHERE state LIKE 'idle in transaction%%') FROM pg_stat_activity WHERE datname='sairo_trial_%s' AND backend_type='client backend';\n" "$index"
        sleep 1
      done) &
    connections=$!
  fi
  # Synthetic diagnostic only. Never add this sampler to release measurements.
  progress_pid=""
  if [[ "$DIAGNOSTICS" == "true" ]]; then
    (
      printf '%s\n' 'epoch_ms,result_inserts,customer_inserts,db_commits,db_rollbacks,blocks_read,blocks_hit,temp_bytes,active,lock_wait,io_wait,statement_calls' > "$result/import-db-progress.csv"
      while true; do
        psql -X -At -F, -v ON_ERROR_STOP=1 -d "sairo_trial_$index" -c "
          SELECT (extract(epoch FROM clock_timestamp())*1000)::bigint,
                 pg_stat_get_tuples_inserted('public.import_row_result'::regclass),
                 pg_stat_get_tuples_inserted('public.customer'::regclass),
                 xact_commit,xact_rollback,blks_read,blks_hit,temp_bytes,
                 (SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND state='active' AND pid<>pg_backend_pid()),
                 (SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'),
                 (SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='IO'),
                 (SELECT sum(calls) FROM pg_stat_statements WHERE dbid=d.datid)
          FROM pg_stat_database d WHERE datname=current_database()" >> "$result/import-db-progress.csv" || exit 1
        sleep 5
      done
    ) &
    progress_pid=$!
  fi
  started="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  code=0
  (cd "$dir" && ./gradlew perfTest --no-daemon \
    --tests '*ScalePerformanceTest.seed' --tests '*ScalePerformanceTest.mixedActiveUsers' \
    --tests '*ScalePerformanceTest.finish') || code=$?
  if [[ -n "$progress_pid" ]]; then
    kill "$progress_pid" 2>/dev/null || code=1
    wait "$progress_pid" 2>/dev/null || true
    if [[ $(wc -l < "$result/import-db-progress.csv") -lt 2 ]]; then code=1; fi
  fi
  kill "$sampler" 2>/dev/null || true
  wait "$sampler" 2>/dev/null || true
  if [[ -n "$pressure" ]]; then
    kill "$pressure" 2>/dev/null || true
    wait "$pressure" 2>/dev/null || true
  fi
  if [[ -n "${pending_sampler:-}" ]]; then
    kill "$pending_sampler" 2>/dev/null || true
    wait "$pending_sampler" 2>/dev/null || true
    unset pending_sampler
    if ! awk -F, 'NF != 3 || $1 !~ /^[0-9]+$/ || $2 !~ /^[0-9]+$/ || $3 !~ /^[0-9]+$/ { invalid=1 }
                  END { exit !(NR >= 2 && !invalid) }' "$result/gin-pending.csv"; then
      echo 'Missing or malformed GIN pending-list samples.' >&2
      trial_status=1
    fi
  fi
  if [[ -n "$connections" ]]; then
    kill "$connections" 2>/dev/null || true
    wait "$connections" 2>/dev/null || true
  fi
  printf '%s\n' "$code" > "$result/exit-code.txt"
  if [[ -n "$cap_root" ]]; then
    cat "$app_group/cpu.stat" > "$result/cpu-cap.stat"
    cat "$db_group/cpu.stat" "$db_group/memory.stat" "$db_group/memory.events" > "$result/db-cap.stat"
  fi
  awk -F'|' '$2 ~ /^ (before|overlap|after) $/ && (NF == 11 || NF == 13) {
    seen[$2]++
    kind = $3; gsub(/ /, "", kind)
    limit = (kind == "목록" || kind == "홈" || kind == "홈달력" || kind == "알림건수" || kind == "계약" || kind == "방문") ? 300 : 500
    p95 = $(NF - 3); p99 = $(NF - 2); verdict = $(NF - 1)
    if (p95 !~ /^[[:space:]]*[0-9]+([.][0-9]+)?[[:space:]]*$/ ||
        p99 !~ /^[[:space:]]*[0-9]+([.][0-9]+)?[[:space:]]*$/ ||
        p95 + 0 > limit || p99 + 0 > 1000 || verdict !~ /^ 통과 $/) {
      print $0 " p95 기준 " limit "ms"
    }
  }
  END {
    if (!seen[" before "] || !seen[" overlap "] || !seen[" after "]) {
      print "반입 전·중·후 구간 표본이 부족합니다."
    }
  }' "$result/summary.md" > "$result/phase-misses.txt" || trial_status=1
  # The phase table does not include the legacy routes, cursor probes or all first requests.
  # A diagnostic JVM can return zero even when one of those scenarios exceeded its limit.
  if ! awk '
    /^## 실패한 구간$/ { footer++; next }
    footer && NF { lines++; if ($0 != "- 없음") bad=1 }
    END { exit !(footer == 1 && lines == 1 && !bad) }
  ' "$result/summary.md"; then
    printf 'Missing or unsuccessful scenario verdict. Check the complete trial summary.\n' >> "$result/phase-misses.txt"
  fi
  if [[ -s "$result/phase-misses.txt" ]]; then
    cat "$result/phase-misses.txt" >> "$GITHUB_STEP_SUMMARY"
    trial_status=1
  fi
  if [[ "$DIAGNOSTICS" == "true" ]]; then
    # Collect physical sizes and cumulative access counters after the requests finish.
    # The snapshot includes fixture setup, so it is not a per-request latency measurement.
    psql -X --csv -v ON_ERROR_STOP=1 -d "sairo_trial_$index" > "$result/read-index-usage.csv" <<'SQL' || trial_status=1
SELECT i.relname, i.indexrelname, i.idx_scan, i.idx_tup_read, i.idx_tup_fetch,
       io.idx_blks_read, io.idx_blks_hit, pg_relation_size(i.indexrelid) AS bytes
FROM pg_stat_user_indexes i JOIN pg_statio_user_indexes io USING (indexrelid)
WHERE i.schemaname = 'public' AND i.relname IN (
  'customer', 'contract', 'property', 'property_owner_occupant', 'visit_coordination')
ORDER BY i.relname, i.indexrelname;
SQL
    psql -X --csv -v ON_ERROR_STOP=1 -d "sairo_trial_$index" > "$result/read-table-usage.csv" <<'SQL' || trial_status=1
SELECT t.relname, t.n_tup_ins, t.n_tup_upd, t.n_tup_hot_upd, t.n_tup_del,
       io.heap_blks_read, io.heap_blks_hit, pg_table_size(t.relid) AS table_bytes,
       pg_indexes_size(t.relid) AS index_bytes
FROM pg_stat_user_tables t JOIN pg_statio_user_tables io USING (relid)
WHERE t.schemaname = 'public' AND t.relname IN (
  'customer', 'contract', 'property', 'property_owner_occupant', 'visit_coordination')
ORDER BY t.relname;
SQL
    [[ $(wc -l < "$result/read-table-usage.csv") == 6 ]] || trial_status=1
    if [[ "$fixture" == true && "$variant" == t ]]; then
      expected_names="$(LC_ALL=C comm -13 <(cut -d'|' -f1 "$PUBLISH/indexes-base.txt" | LC_ALL=C sort) \
        <(cut -d'|' -f1 "$PUBLISH/indexes-fixture.txt" | LC_ALL=C sort) | LC_ALL=C sort)" || trial_status=1
      while IFS= read -r name; do
        grep -Fq ",$name," "$result/read-index-usage.csv" || trial_status=1
      done <<< "$expected_names"
    fi
    docker logs --since "$started" pgcontainer > "$result/postgres.log" 2>&1 || trial_status=1
    if [[ "$fixture" == true ]]; then
      python3 "$HEAD_DIR/.github/scripts/contract_first.py" "$result" "$variant" \
        > "$result/contract-first.csv" || trial_status=1
    fi
    if [[ -s "$result/profile.jfr" ]] && [[ -s "$result/mixed-import-stages.csv" ]]; then
      python3 "$HEAD_DIR/.github/scripts/jfr_hot.py" "$result/profile.jfr" "$result/mixed-import-stages.csv" > "$result/jfr-hot.txt" 2>&1 || true
      rm -f "$result/profile.jfr"
    fi
  fi
  psql -X -d postgres -c "SELECT pg_size_pretty(pg_database_size('sairo_trial_${index}'))" > "$result/dbsize.txt" || true
  if [[ "$fixture" == true || "$native_diagnostic" == true || "$PERF_ENFORCE" == true ]]; then
    python3 "$HEAD_DIR/.github/scripts/check_overlap_scope.py" "$result" || trial_status=1
  fi
  if (( code != 0 )) || [[ ! -s "$result/mixed-http-timeline.csv" ]]; then
    trial_status=1
  fi
  complete=true
  if [[ "$PERF_ENFORCE" == true ]]; then
    python3 "$HEAD_DIR/.github/scripts/check_trial_complete.py" "$result" || complete=false
  fi
  if [[ "$setting_only" == true ]]; then
    settle_trial "$index-$variant" "$sha" "$control" "$complete" "$trial_status" || true
    if (( code != 0 )) || [[ ! -s "$result/mixed-http-timeline.csv" ]]; then status=1; fi
    continue
  fi
  settle_trial "$index-$variant" "$sha" "$control" "$complete" "$trial_status" || status=1
done

set_disk 0 0 "rbps=max wbps=max riops=max wiops=max" || status=1

if [[ "$setting_only" == true ]]; then
  cat "$PUBLISH/verdicts.txt" >> "$GITHUB_STEP_SUMMARY" || true
  exit "$status"
fi

fingerprint_mismatches() {
  awk -F'|' 'NR == FNR { key[FNR] = $1 "|" $2 "|" $3; row[FNR] = $1 "|" $2 "|" $3 "|" $4 "|" $5 "|" $6; ok[FNR] = ($4 == "200"); next }
    { if ($1 "|" $2 "|" $3 != key[FNR]) bad++; else if (ok[FNR] && $1 "|" $2 "|" $3 "|" $4 "|" $5 "|" $6 != row[FNR]) bad++ }
    END { print bad + 0 }' "$PUBLISH/legacy-fingerprint-a.txt" "$PUBLISH/legacy-fingerprint-b.txt"
}

fingerprint_status=0
for side in a b; do
  if [[ "$side" == "a" ]]; then dir="$BASE_DIR"; else dir="$HEAD_DIR"; fi
  rm -f "$PUBLISH/legacy-fingerprint-$side.txt"
  if ! psql -X -v ON_ERROR_STOP=1 -d postgres -c "CREATE DATABASE sairo_fingerprint_$side TEMPLATE sairo"; then
    fingerprint_status=1
    continue
  fi
  export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:5432/sairo_fingerprint_${side}?options=-c%20statement_timeout=20000"
  export SPRING_APPLICATION_JSON='{"sairo":{"launch":{"customer-intake":true}},"spring":{"data":{"redis":{"database":9}}}}'
  export PERF_RESULT_DIR="$RUNNER_TEMP/fingerprint-$side"
  mkdir -p "$PERF_RESULT_DIR"
  export PERF_FINGERPRINT_FILE="$PUBLISH/legacy-fingerprint-$side.txt"
  unset PERF_JVM_ARGS PERF_MAX_HEAP PERF_PRODUCTION_RUNTIME
  (cd "$dir" && ./gradlew perfTest --no-daemon \
    --tests '*ScalePerformanceTest.seed' --tests '*ScalePerformanceTest.legacyKeywordFingerprint') || fingerprint_status=1
  unset PERF_FINGERPRINT_FILE
  psql -X -d postgres -c "DROP DATABASE sairo_fingerprint_$side" >/dev/null || true
done
{
  printf '# 구 고객 목록 응답 대조(시드 복사본, a=%s, b=%s)\n\n' "$BASE_SHA" "$HEAD_SHA"
  printf -- '- 대상: 대형 사무소, 키워드 10종(일치 많음·적음·없음, 병합된 고객 이름)\n'
  printf -- '  - GET /api/customers?keyword, POST /api/customers/search: 0·3·40쪽\n'
  printf -- '  - POST /api/customers/slice: 허용 정렬 전부와 기본 정렬, 0·3·40쪽\n'
  printf -- '- 비교: 상태, totalElements 또는 hasNext, 행 id 순서 해시. 항목 전체 해시가 달라도 표시만 한다\n\n'
  fingerprint_lines="$(wc -l < "$PUBLISH/legacy-fingerprint-b.txt" 2>/dev/null || echo 0)"
  if [[ -s "$PUBLISH/legacy-fingerprint-a.txt" && -s "$PUBLISH/legacy-fingerprint-b.txt" ]] \
    && [[ "$fingerprint_lines" -eq 180 ]] \
    && [[ "$(wc -l < "$PUBLISH/legacy-fingerprint-a.txt")" -eq "$fingerprint_lines" ]] \
    && [[ "$(fingerprint_mismatches)" == 0 ]] \
    && ! cut -d'|' -f4 "$PUBLISH/legacy-fingerprint-b.txt" | grep -qv '^200$'; then
    base_errors="$(cut -d'|' -f4 "$PUBLISH/legacy-fingerprint-a.txt" | grep -cv '^200$' || true)"
    printf -- '- 판정: 일치(%s개 요청, 기준 제품이 200이 아니어서 비교에서 뺀 요청 %s개)\n' "$fingerprint_lines" "$base_errors"
    if (( base_errors > 0 )); then
      printf -- '- 기준 제품 오류 요청(후보는 모두 200, 결과는 통합 시험의 독립 기준이 검증)\n\n```\n'
      awk -F'|' '$4 != "200" { print $1 "|" $2 "|" $3 "|" $4 }' "$PUBLISH/legacy-fingerprint-a.txt"
      printf '```\n'
    fi
    if ! cmp -s "$PUBLISH/legacy-fingerprint-a.txt" "$PUBLISH/legacy-fingerprint-b.txt"; then
      printf -- '- 참고: 항목 전체 해시가 다른 요청이 있다\n'
    fi
  else
    fingerprint_status=1
    printf -- '- 판정: 불일치, 200 아닌 응답 또는 표본 누락(a %s줄, b %s줄)\n\n```\n' \
      "$(wc -l < "$PUBLISH/legacy-fingerprint-a.txt" 2>/dev/null || echo 0)" "$fingerprint_lines"
    diff <(cut -d'|' -f1-6 "$PUBLISH/legacy-fingerprint-a.txt" 2>/dev/null) <(cut -d'|' -f1-6 "$PUBLISH/legacy-fingerprint-b.txt" 2>/dev/null) | cut -d'|' -f1,3-6 | head -40
    for side in a b; do
      awk -F'|' -v side="$side" '$4 != "200" { print side ": " $1 "|" $2 "|" $3 "|" $4 }' "$PUBLISH/legacy-fingerprint-$side.txt" 2>/dev/null | head -20
    done
    printf '```\n'
  fi
} > "$PUBLISH/legacy-fingerprint.md"
cat "$PUBLISH/legacy-fingerprint.md" >> "$GITHUB_STEP_SUMMARY" || true
if (( fingerprint_status )); then
  status=1
fi

python3 "$HEAD_DIR/.github/scripts/overlap_compare.py" "$PUBLISH" > "$PUBLISH/compare.md" || status=1
cat "$PUBLISH/compare.md" "$PUBLISH/verdicts.txt" >> "$GITHUB_STEP_SUMMARY" || true
exit "$status"
