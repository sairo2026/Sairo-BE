#!/usr/bin/env bash
set -uo pipefail
[[ "$ENFORCE_OVERLAP_SLO" == false && "$TRIAL_ORDER" == "t,s,t,t" && "$CPU_CAP_PERCENT" == 200 ]] || exit 1
echo 'Startup probe only. No import, no release verdict.' >> "$GITHUB_STEP_SUMMARY"

HEAD_DIR="$GITHUB_WORKSPACE"
BASE_DIR="$RUNNER_TEMP/base-source"
PUBLISH="$GITHUB_WORKSPACE/publish"
mkdir -p "$PUBLISH"
export PGHOST=127.0.0.1 PGPORT=5432 PGUSER=postgres PGPASSWORD=""

{
  printf 'CPU %s\n' "$(nproc)"
  lscpu | grep -E '^(Model name|CPU MHz|CPU max MHz|L3 cache|Hypervisor vendor):' || true
  free -m
  psql -X -At -d postgres -c 'select version()'
} > "$PUBLISH/environment.txt"

db_settings="$(psql -X -At -F '|' -v ON_ERROR_STOP=1 -d postgres -c "SELECT name, setting FROM pg_settings WHERE name IN ('effective_cache_size', 'shared_buffers', 'max_connections', 'jit', 'work_mem', 'max_parallel_workers_per_gather', 'server_version_num') ORDER BY name")" || exit 1
printf '%s\n' "$db_settings" >> "$PUBLISH/environment.txt"
case "${PRODUCTION_DB_SETTINGS:-false}" in
  true)
    grep -qxF 'effective_cache_size|65536' <<<"$db_settings" &&
      grep -qxF 'max_connections|100' <<<"$db_settings" &&
      grep -qxF 'shared_buffers|32768' <<<"$db_settings" || exit 1
    ;;
  rds-20261217)
    expected=$'effective_cache_size|46162\njit|off\nmax_connections|79\nmax_parallel_workers_per_gather|2\nserver_version_num|170010\nshared_buffers|23081\nwork_mem|4096'
    if [[ "$db_settings" != "$expected" ]]; then
      echo "운영 PostgreSQL 실측 프로필과 실제 시험 설정이 다릅니다." >&2
      exit 1
    fi
    ;;
esac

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
  if [[ "$PERF_LARGE_PROPERTIES,$PERF_LARGE_CUSTOMERS,$PERF_MID_OFFICES,$PERF_MID_PROPERTIES,$PERF_MID_CUSTOMERS,$USERS" != "1000000,1000000,24,10000,10000,100" ]]; then
    echo 'distinct-same-read-26 requires large properties/customers 1000000, mid offices 24, mid properties/customers 10000, overlap users 100.' >&2
    exit 1
  fi
fi
export PERF_ITERATIONS="$ITERATIONS" PERF_MIXED_USERS="$USERS" PERF_MIXED_HTTP=true
export PERF_ENFORCE="${ENFORCE_OVERLAP_SLO:-false}" PERF_MIXED_IMPORT=true PERF_IMPORT_ROWS="$IMPORT_ROWS"
export PERF_OVERLAP_ENFORCE="$PERF_ENFORCE"
if [[ "$PERF_ENFORCE" == "true" ]]; then
  printf 'Mode: release SLO verification. A failed control or endpoint target fails the run.\n' >> "$GITHUB_STEP_SUMMARY"
else
  printf 'Mode: diagnostic measurement. Consult each trial report for failed controls and service targets.\n' >> "$GITHUB_STEP_SUMMARY"
fi
export SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/sairo?options=-c%20statement_timeout=20000'
export SPRING_APPLICATION_JSON='{"sairo":{"launch":{"customer-intake":true}}}'

git fetch --no-tags --depth=1 origin "$BASE_SHA"
git worktree add --detach "$BASE_DIR" HEAD
HEAD_SHA="$(git -C "$HEAD_DIR" rev-parse HEAD)"
(cd "$BASE_DIR" && git rm -rq src/main src/test && git checkout "$BASE_SHA" -- src/main src/test \
  && git checkout "$HEAD_SHA" -- src/test/java/com/sairo/be/perf src/test/resources/perf)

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
    a | c | e | f | g | w | s) has_base=1 ;;
    *) has_head=1 ;;
  esac
done
if (( ! has_base || ! has_head )); then
  printf '시도 순서에 기준 제품과 후보 제품이 모두 있어야 한다: %s\n' "$TRIAL_ORDER" >&2
  exit 1
fi
for i in "${!ORDER[@]}"; do
  psql -X -v ON_ERROR_STOP=1 -d postgres -c "CREATE DATABASE sairo_trial_$((i + 1)) TEMPLATE sairo"
done

cap_root=""
cpu_cap="${CPU_CAP_PERCENT:-0}"
if [[ ! "$cpu_cap" =~ ^(0|[1-9][0-9]{0,2})$ ]]; then
  echo "잘못된 CPU 상한: $cpu_cap" >&2
  exit 1
fi
if (( cpu_cap > 0 )); then
  cap_root="/sys/fs/cgroup/sairo-perf-$$"
  sudo mkdir "$cap_root" || exit 1
  quota="$((cpu_cap * 1000)) 100000"
  echo "$quota" | sudo tee "$cap_root/cpu.max" >/dev/null || exit 1
  [[ "$(cat "$cap_root/cpu.max")" == "$quota" ]] || exit 1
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
    group="$(sed -n 's/^0:://p' "/proc/$pid/cgroup")"
    [[ -n "$group" && "$group" != / ]] || exit 1
    readarray -t members < <(sudo cat "/sys/fs/cgroup${group}/cgroup.procs")
    for member in "${members[@]}"; do
      echo "$member" | sudo tee "$cap_root/cgroup.procs" >/dev/null || exit 1
    done
    grep -qxF "0::${cap_root#/sys/fs/cgroup}" "/proc/$pid/cgroup" || exit 1
  done
  echo "$$" | sudo tee "$cap_root/cgroup.procs" >/dev/null || exit 1
  grep -qxF "0::${cap_root#/sys/fs/cgroup}" "/proc/$$/cgroup" || exit 1
  printf 'CPU 상한 %s%% (cgroup cpu.max %s, PG PID %s, Redis PID %s)\n' \
    "$cpu_cap" "$quota" "$postgres_pid" "$redis_pid" >> "$PUBLISH/environment.txt"
fi
status=0
probe_new_migrations || status=1
index=0
for variant in "${ORDER[@]}"; do
  index=$((index + 1))
  tweak=""
  case "$variant" in
    e) tweak="fastupdate = off" ;;
    f | h) tweak="gin_pending_list_limit = 256" ;;
    g) tweak="gin_pending_list_limit = 64" ;;
  esac
  export PERF_IMPORT_DELAY_MS=3000
  if [[ "$variant" == "w" || "$variant" == "x" ]]; then
    export PERF_IMPORT_DELAY_MS=30000
  fi
  if [[ "$variant" == "a" || "$variant" == "c" || "$variant" == "e" || "$variant" == "f" || "$variant" == "g" || "$variant" == "w" || "$variant" == "s" ]]; then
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
  mkdir -p "$result"
  printf '%s\n' "$sha" > "$result/sha.txt"
  if [[ "$variant" == "s" || "$variant" == "t" ]]; then
    # Compare both revisions on the same additive indexes and test idempotent re-entry.
    [[ "$PGHOST" == 127.0.0.1 ]] || exit 1
    trial_db="sairo_trial_${index}"
    # PGHOST is the client endpoint. After Docker port forwarding PostgreSQL
    # sees the bridge address, which must come from the fixture, not the DB.
    trial_server_addr="$(docker inspect --type container --format '{{json .NetworkSettings.Networks}}' pgcontainer |
      python3 "$HEAD_DIR/.github/scripts/trial_server_address.py" "${PG_HOST_NETWORK:-false}")" || exit 1
    psql -X -v ON_ERROR_STOP=1 -v isolated_perf=1 -d "$trial_db" \
      -f "$HEAD_DIR/tools/perf/prepare-v128-list-index-fixture.sql" \
      -f "$HEAD_DIR/deploy/db-runtime/apply-v128.sql" > "$result/index-fixture.txt" || exit 1
    trial_cluster="$(psql -X -At -v ON_ERROR_STOP=1 -d "$trial_db" -c 'SELECT system_identifier FROM pg_control_system()')" || exit 1
    for attempt in 1 2; do
      psql -X -v ON_ERROR_STOP=1 -v expected_db="$trial_db" \
        -v expected_cluster="$trial_cluster" -v expected_server_addr="$trial_server_addr" -d "$trial_db" \
        -f "$HEAD_DIR/deploy/scripts/build-v128-list-indexes.sql" > "$result/index-$attempt.txt" || exit 1
    done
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
  printf -v SPRING_APPLICATION_JSON '{"sairo":{"launch":{"customer-intake":true}%s},"spring":{"data":{"redis":{"database":%d}}}}' "$prefix_budget" "$index"
  export PERF_PGSS=false
  unset PERF_JVM_ARGS
  if [[ "$DIAGNOSTICS" == "true" ]]; then
    export PERF_PGSS=true
    export PERF_JVM_ARGS="-XX:StartFlightRecording=filename=$result/profile.jfr,settings=profile,dumponexit=true -Xlog:gc:file=$result/gc.log:time,uptime"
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
    psql -X -d "sairo_trial_${index}" -c 'CREATE EXTENSION IF NOT EXISTS pageinspect' > /dev/null
    (
      while true; do
        psql -X -At -F, -d "sairo_trial_${index}" -c "SELECT (extract(epoch from clock_timestamp()) * 1000)::bigint, (gin_metapage_info(get_raw_page('ix_customer_name_trgm', 0))).n_pending_pages, (gin_metapage_info(get_raw_page('ix_customer_name_trgm', 0))).n_pending_heap_tuples" >> "$result/gin-pending.csv" 2>/dev/null
        sleep 1
      done
    ) &
    pending_sampler=$!
  fi
  export PERF_ENFORCE=true PERF_REQUEST_ATTRIBUTION=true
  export PERF_JVM_ARGS="-Xlog:gc,safepoint:file=$result/gc.log:time,uptime"
  python3 "$HEAD_DIR/.github/scripts/cpu_sampler.py" "$result/cpu.csv" &
  sampler=$!
  python3 "$HEAD_DIR/.github/scripts/ramp_pressure.py" "$cap_root" "$result/pressure.csv" &
  pressure=$!
  started="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  code=0
  (cd "$dir" && ./gradlew perfTest --no-daemon \
    --tests '*ScalePerformanceTest.seed' --tests '*ScalePerformanceTest.coldRampOnly' \
    --tests '*ScalePerformanceTest.finish') || code=$?
  unset PERF_REQUEST_ATTRIBUTION
  kill "$pressure" 2>/dev/null || true
  wait "$pressure" 2>/dev/null || true
  if [[ ! -s "$result/pressure.csv" ]] || [[ "$(wc -l < "$result/pressure.csv")" -lt 100 ]]; then
    status=1
  fi
  kill "$sampler" 2>/dev/null || true
  wait "$sampler" 2>/dev/null || true
  if [[ -n "${pending_sampler:-}" ]]; then
    kill "$pending_sampler" 2>/dev/null || true
    wait "$pending_sampler" 2>/dev/null || true
    unset pending_sampler
  fi
  printf '%s\n' "$code" > "$result/exit-code.txt"
  if [[ -n "$cap_root" ]]; then
    cat "$cap_root/cpu.stat" > "$result/cpu-cap.stat"
  fi
  if (( code != 0 )) || [[ ! -s "$result/warmup.txt" || ! -s "$result/request-attribution.csv" ]] || [[ "$(wc -l < "$result/mixed-http-timeline.csv")" != 101 ]]; then
    status=1
  fi
done
exit "$status"
