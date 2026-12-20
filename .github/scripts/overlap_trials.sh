#!/usr/bin/env bash
set -uo pipefail

focused_candidate=false
IO_SPEC=""
if [[ "$TRIAL_ORDER" == io-plan-b=* ]]; then
  IO_SPEC="${TRIAL_ORDER#io-plan-b=}"
  TRIAL_ORDER=io-plan-b
fi
export PERF_COLD_REQUEST_TRACE=false
export PERF_COLD_EDGE_ONLY=false
export PERF_COLD_QUERY_PLANS=false
import_trace=false
if [[ "$TRIAL_ORDER" == cold-trace-b || "$TRIAL_ORDER" == cold-edge-b ||
      "$TRIAL_ORDER" == cold-plan-b || "$TRIAL_ORDER" == import-trace-b ||
      "$TRIAL_ORDER" == recent-cover-plan-b || "$TRIAL_ORDER" == compact-cover-plan-b ||
      "$TRIAL_ORDER" == io-plan-b || "$TRIAL_ORDER" == probe-plan-b ]]; then
  if [[ "$DIAGNOSTICS" != false || "$ENFORCE_OVERLAP_SLO" != true || "$CPU_CAP_PERCENT" != 200 ||
        "$PRODUCTION_DB_SETTINGS" != rds-20261217 || "$USERS" != 100 ||
        "${PERF_PHASE_COVERAGE:-false}" != true ]]; then
    printf '요청 진단은 운영 DB·CPU 200%%·100명 및 역할별 구간이 필요합니다.\n' >&2
    exit 1
  fi
  export PERF_COLD_REQUEST_TRACE=true
  if [[ "$TRIAL_ORDER" == cold-edge-b || "$TRIAL_ORDER" == cold-plan-b ||
        "$TRIAL_ORDER" == recent-cover-plan-b || "$TRIAL_ORDER" == compact-cover-plan-b ||
        "$TRIAL_ORDER" == io-plan-b || "$TRIAL_ORDER" == probe-plan-b ]]; then
    export PERF_COLD_EDGE_ONLY=true
  fi
  if [[ "$TRIAL_ORDER" == cold-plan-b || "$TRIAL_ORDER" == recent-cover-plan-b ||
        "$TRIAL_ORDER" == compact-cover-plan-b || "$TRIAL_ORDER" == io-plan-b ||
        "$TRIAL_ORDER" == probe-plan-b ]]; then
    export PERF_COLD_QUERY_PLANS=true
  fi
  if [[ "$TRIAL_ORDER" == import-trace-b ]]; then
    if [[ "$IMPORT_ROWS" != 10000 ]]; then
      printf '반입 경합 진단은 실제 저장할 CSV 1만 행이 필요합니다.\n' >&2
      exit 1
    fi
    import_trace=true
    export PERF_COLD_QUERY_PLANS=true
  fi
  focused_candidate=true
  ORDER=(b)
  if [[ "$TRIAL_ORDER" == recent-cover-plan-b ]]; then
    ORDER=(b j)
  elif [[ "$TRIAL_ORDER" == compact-cover-plan-b ]]; then
    ORDER=(b k k b)
  elif [[ "$TRIAL_ORDER" == probe-plan-b ]]; then
    ORDER=(b)
  elif [[ "$TRIAL_ORDER" == io-plan-b ]]; then
    ORDER=(b b b b)
    IFS=',' read -ra IO_VALUES <<< "$IO_SPEC"
    if [[ "${#IO_VALUES[@]}" -ne 4 ]]; then
      printf 'io-plan-b에는 시도 순서를 io-plan-b=1,32,64,200처럼 값 네 개와 함께 줘야 합니다.\n' >&2
      exit 1
    fi
    for io_value in "${IO_VALUES[@]}"; do
      if [[ ! "$io_value" =~ ^[0-9]{1,4}$ ]]; then
        printf 'effective_io_concurrency는 0~9999 정수여야 합니다: %s\n' "$io_value" >&2
        exit 1
      fi
    done
  fi
elif [[ "$TRIAL_ORDER" == focus-b ]]; then
  if [[ "$DIAGNOSTICS" != false || "$ENFORCE_OVERLAP_SLO" != true ]]; then
    printf '후보 집중 시험은 비계측, 서비스 기준 강제 설정이 필요합니다.\n' >&2
    exit 1
  fi
  focused_candidate=true
  ORDER=(b)
else
  IFS=',' read -ra ORDER <<< "$TRIAL_ORDER"
fi
has_base=0
has_head=0
for variant in "${ORDER[@]}"; do
  case "$variant" in
    a | c | e | f | g | w) has_base=1 ;;
    b | d | h | i | j | k | n | x) has_head=1 ;;
    *) printf '지원하지 않는 시도: %s\n' "$variant" >&2; exit 1 ;;
  esac
done
if [[ "$focused_candidate" != true ]] && (( ! has_base || ! has_head )); then
  printf '시도 순서에 기준 제품과 후보 제품이 모두 있어야 한다: %s\n' "$TRIAL_ORDER" >&2
  exit 1
fi

if [[ ! "${BASE_SHA:-}" =~ ^[0-9a-f]{40}$ ]]; then
  printf '기준 제품 SHA는 전체 40자리 커밋이어야 합니다.\n' >&2
  exit 1
fi

HEAD_DIR="$GITHUB_WORKSPACE"
BASE_DIR="$RUNNER_TEMP/base-source"
PUBLISH="$GITHUB_WORKSPACE/publish"
mkdir -p "$PUBLISH"
bash "$HEAD_DIR/.github/scripts/overlap_identity.sh" "$HEAD_DIR" "$PUBLISH/runtime-identity.txt" || exit 1
export PGHOST=127.0.0.1 PGPORT=5432 PGUSER=postgres PGPASSWORD=""
stamp() { printf '[%s] %s\n' "$(date -u +%H:%M:%S)" "$*"; }
relation_sizes() {
  psql -X -Atq -F ' ' -d sairo -c "SELECT relname || '=' || pg_total_relation_size(oid) FROM pg_class WHERE relkind = 'r' AND relnamespace = 'public'::regnamespace AND relname IN ('customer', 'property', 'property_owner_occupant', 'customer_consultation', 'property_offer', 'customer_demand_condition', 'customer_summary_delta', 'customer_summary_count') ORDER BY relname" 2>&1 | tr '\n' ' ' | head -c 700
}
heartbeat() {
  while true; do
    sleep 120
    line="진행 표시: $(psql -X -Atq -d postgres -c "SELECT count(*) FILTER (WHERE state = 'active') || ' active/' || count(*) || ' sessions, ' || coalesce((SELECT string_agg(datname || '=' || pg_size_pretty(pg_database_size(datname)), ' ') FROM pg_database WHERE datname LIKE 'sairo%'), '') FROM pg_stat_activity" 2>&1 | head -c 400) 관계 크기(바이트): $(relation_sizes)"
    stamp "$line"
    printf '[%s] %s\n' "$(date -u +%H:%M:%S)" "$line" >> "$PUBLISH/heartbeat.log"
  done
}
dump_stall_state() {
  local dir="$1"
  mkdir -p "$dir"
  psql -X -d postgres -c "SELECT pid, datname, state, wait_event_type, wait_event, now() - query_start AS running, now() - xact_start AS in_xact, left(query, 300) AS query FROM pg_stat_activity WHERE pid <> pg_backend_pid() ORDER BY query_start" > "$dir/pg_stat_activity.txt" 2>&1 || true
  psql -X -d postgres -c "SELECT locktype, mode, granted, count(*) FROM pg_locks GROUP BY 1, 2, 3 ORDER BY 4 DESC" > "$dir/pg_locks.txt" 2>&1 || true
  psql -X -d postgres -c "SELECT pid, pg_blocking_pids(pid) AS blocked_by, wait_event_type, wait_event FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0" > "$dir/pg_blocking.txt" 2>&1 || true
  psql -X -d postgres -c "SELECT datname, pg_size_pretty(pg_database_size(datname)) FROM pg_database ORDER BY datname" > "$dir/database-sizes.txt" 2>&1 || true
  psql -X -d sairo -c "SELECT relname, relkind, pg_size_pretty(pg_total_relation_size(oid)) AS total FROM pg_class WHERE relnamespace = 'public'::regnamespace AND relkind IN ('r', 'i') ORDER BY pg_total_relation_size(oid) DESC LIMIT 25" > "$dir/relation-sizes.txt" 2>&1 || true
  docker logs --tail 300 pgcontainer > "$dir/pg-log-tail.txt" 2>&1 || true
  ps -eo pid,etimes,pcpu,rss,args --sort=-pcpu 2>/dev/null | head -15 | cut -c1-220 > "$dir/processes.txt" || true
}
heartbeat &
heartbeat_pid=$!
trap 'kill "$heartbeat_pid" 2>/dev/null' EXIT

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
export PERF_ITERATIONS="$ITERATIONS" PERF_MIXED_USERS="$USERS" PERF_MIXED_HTTP=true
export PERF_ENFORCE="${ENFORCE_OVERLAP_SLO:-false}" PERF_MIXED_IMPORT=true PERF_IMPORT_ROWS="$IMPORT_ROWS"
export PERF_OVERLAP_ENFORCE="$PERF_ENFORCE"
export PERF_IMPORT_EXECUTOR=sync
export PERF_HIKARI_MAX_POOL_SIZE=12
export PERF_HIKARI_MIN_IDLE=12
if [[ "$PERF_ENFORCE" == true ]]; then
  export PERF_IMPORT_EXECUTOR=async
  export PERF_HIKARI_MAX_POOL_SIZE=10
  export PERF_HIKARI_MIN_IDLE=5
fi
unset PERF_COLD_RESET_SCRIPT
if [[ "$PERF_ENFORCE" == "true" && "$DIAGNOSTICS" == "false" &&
      "$PRODUCTION_DB_SETTINGS" == "rds-20261217" && "$CPU_CAP_PERCENT" == "200" ]]; then
  export PERF_COLD_RESET_SCRIPT="$HEAD_DIR/.github/scripts/cold_overlap_database.sh"
fi
if [[ "${PERF_PHASE_COVERAGE:-false}" == "true" ]]; then
  if [[ "${PERF_BUSINESS_MIX:-false}" != "true" ||
        "${PERF_IDENTICAL_CUSTOMER_READ:-false}" != "true" ||
        "${PERF_PROPERTY_FE_PATHS:-false}" != "true" ||
        "${PERF_ENFORCE}" != "true" ]]; then
    printf '반입 구간 표본에는 distinct-same-read·fe_paths·enforce_overlap_slo가 필요합니다.\n' >&2
    exit 1
  fi
  printf '반입 구간별 독립 경로 표본 보강\n' >> "$PUBLISH/environment.txt"
fi
if [[ "$PERF_ENFORCE" == "true" && "$PERF_COLD_REQUEST_TRACE" != true ]]; then
  printf 'Mode: release SLO verification. A failed control or endpoint target fails the run.\n' >> "$GITHUB_STEP_SUMMARY"
else
  printf 'Mode: diagnostic measurement. Consult each trial report for failed controls and service targets.\n' >> "$GITHUB_STEP_SUMMARY"
fi
{
  printf 'run_id|%s\n' "${GITHUB_RUN_ID:-}"
  printf 'run_attempt|%s\n' "${GITHUB_RUN_ATTEMPT:-}"
  printf 'base_sha|%s\n' "$BASE_SHA"
  printf 'trial_order|%s\n' "$TRIAL_ORDER"
  printf 'focused_candidate|%s\n' "$focused_candidate"
  printf 'enforce|%s\n' "$PERF_ENFORCE"
  printf 'phase_coverage|%s\n' "${PERF_PHASE_COVERAGE:-false}"
  if [[ "$PERF_COLD_REQUEST_TRACE" == true ]]; then
    printf 'diagnostics|true\n'
  else
    printf 'diagnostics|%s\n' "$DIAGNOSTICS"
  fi
  if [[ -n "${PERF_COLD_RESET_SCRIPT:-}" ]]; then
    printf 'cold_reset|true\n'
  else
    printf 'cold_reset|false\n'
  fi
  printf 'db_profile|%s\n' "$PRODUCTION_DB_SETTINGS"
  printf 'users|%s\n' "$USERS"
  printf 'iterations|%s\n' "$ITERATIONS"
  printf 'business_mix|%s\n' "$PERF_BUSINESS_MIX"
  printf 'import_executor|%s\n' "$PERF_IMPORT_EXECUTOR"
  printf 'member_hikari_max_pool_size|%s\n' "$PERF_HIKARI_MAX_POOL_SIZE"
  printf 'member_hikari_min_idle|%s\n' "$PERF_HIKARI_MIN_IDLE"
  printf 'same_fe_paths|%s\n' "$PERF_IDENTICAL_CUSTOMER_READ"
  printf 'property_fe_paths|%s\n' "$PERF_PROPERTY_FE_PATHS"
  printf 'large_customers|%s\n' "$PERF_LARGE_CUSTOMERS"
  printf 'large_properties|%s\n' "$PERF_LARGE_PROPERTIES"
  printf 'mid_offices|%s\n' "$PERF_MID_OFFICES"
  printf 'mid_properties|%s\n' "$PERF_MID_PROPERTIES"
  printf 'mid_customers|%s\n' "$PERF_MID_CUSTOMERS"
  printf 'import_rows|%s\n' "$IMPORT_ROWS"
  printf 'preview_offices|%s\n' "$PERF_MIXED_PREVIEW_OFFICES"
} > "$PUBLISH/trial-configuration.txt"
export SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/sairo?options=-c%20statement_timeout=20000'
export SPRING_APPLICATION_JSON='{"sairo":{"launch":{"customer-intake":true}}}'

git fetch --no-tags --depth=1 origin "$BASE_SHA" || exit 1
[[ "$(git rev-parse --verify 'FETCH_HEAD^{commit}')" == "$BASE_SHA" ]] || exit 1
git worktree add --detach "$BASE_DIR" HEAD || exit 1
HEAD_SHA="$(git -C "$HEAD_DIR" rev-parse HEAD)" || exit 1
(cd "$BASE_DIR" && git rm -rq src/main src/test && git checkout "$BASE_SHA" -- src/main src/test \
  && git checkout "$HEAD_SHA" -- src/test/java/com/sairo/be/perf src/test/resources/perf \
    ':(exclude)src/test/java/com/sairo/be/perf/AssistedImportScaleIntegrationTest.java') || exit 1

# Resolve dependencies before writing the shared seed, so retrying a download cannot replay a trial.
mkdir -p "$HOME/.gradle/init.d"
cp "$HEAD_DIR/.github/scripts/gradle-harness-mirror.init.gradle" "$HOME/.gradle/init.d/gradle-harness-mirror.init.gradle"
base_log="$RUNNER_TEMP/base-resolve.log"
base_resolved=false
for base_attempt in 1 2 3 4 5 6; do
  if (cd "$BASE_DIR" && bash "$HEAD_DIR/deploy/scripts/run-ci-gradle.sh" testClasses sairoHarnessResolveJars --no-daemon) 2>&1 | tee "$base_log"; then
    base_resolved=true
    break
  fi
  if grep -Eq "Received status code 429|Too Many Requests" "$base_log" && [[ "${SAIRO_HARNESS_MAVEN_MIRROR:-false}" != true ]]; then
    export SAIRO_HARNESS_MAVEN_MIRROR=true
    {
      printf '기준 소스 의존성 해석이 HTTP 429를 만나 시험 하네스에서만 공용 Maven Central 미러를 앞에 두었다.\n'
      printf '미러: https://maven-central.storage-download.googleapis.com/maven2/ (계정·키 없음, 읽기 전용)\n'
      printf '시각: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    } >> "$PUBLISH/gradle-mirror-used.txt"
    printf '기준 소스 의존성 해석이 429를 만나 이후 시도부터 공용 미러를 앞에 둡니다.\n' >&2
  fi
  if (( base_attempt == 6 )); then
    printf '기반 소스 의존성 해석이 여섯 번 모두 실패했습니다.\n' >&2
    break
  fi
  base_wait="$((base_attempt * 90 + RANDOM % 31))"
  printf '기반 소스 의존성 해석 %s번째 시도가 실패했습니다. %s초 뒤 다시 시도합니다.\n' "$base_attempt" "$base_wait" >&2
  sleep "$base_wait"
done
[[ "$base_resolved" == true ]] || exit 1

export PERF_RESULT_DIR="$RUNNER_TEMP/seed-result"
stamp "기준 소스 시드 시작 base_sha=$BASE_SHA"
seed_started_epoch="$(date +%s)"
seed_status=0
(cd "$BASE_DIR" && timeout --kill-after=30 2400 ./gradlew perfTest --no-daemon \
  --tests '*ScalePerformanceTest.seed' --tests '*ScalePerformanceTest.finish') || seed_status=$?
if [[ "$seed_status" -ne 0 ]]; then
  stamp "기준 소스 시드 실패 또는 40분 초과 status=$seed_status, 정지 상태를 산출물에 기록"
  dump_stall_state "$PUBLISH/seed-stall"
  exit 1
fi
seed_seconds=$(( $(date +%s) - seed_started_epoch ))
stamp "기준 소스 시드 끝 ${seed_seconds}초"
seed_delta_expr="'표 없음'"
if [[ "$(psql -X -Atq -d sairo -c "SELECT to_regclass('public.customer_summary_delta') IS NOT NULL" 2>&1)" == t ]]; then
  seed_delta_expr="(SELECT count(*) FROM customer_summary_delta)::text"
fi
seed_rows="$(psql -X -Atq -d sairo -c "SELECT (SELECT count(*) FROM customer) || '|' || (SELECT count(*) FROM property) || '|' || $seed_delta_expr" 2>&1)"
stamp "시드 적재 처리량: 고객|매물|요약 변경분 행 수 $seed_rows, 소요 ${seed_seconds}초(고객+매물 합계 행/초는 위 행 수를 소요 초로 나눈 값)"
printf 'seed_seconds|%s\nseed_rows|%s\n' "$seed_seconds" "$seed_rows" > "$PUBLISH/seed-throughput.txt"
write_seed_counts() {
  psql -X -v ON_ERROR_STOP=1 -d "$1" -At -F, <<'SQL'
SELECT kind, office_id, n_props, n_cust,
    (SELECT count(*) FROM property p WHERE p.office_id = s.office_id),
    (SELECT count(*) FROM customer c WHERE c.office_id = s.office_id)
FROM perf_seed_office s ORDER BY kind, office_id;
SQL
}
write_seed_counts sairo > "$PUBLISH/seed-counts.csv" || exit 1
large=0
mid=0
general=0
expected_general=0
if [[ "${PERF_PHASE_COVERAGE:-false}" == "true" ]]; then expected_general=1; fi
while IFS=, read -r kind office declared_props declared_cust actual_props actual_cust; do
  if [[ "$kind" == LARGE && "$declared_props,$declared_cust,$actual_props,$actual_cust" == "$PERF_LARGE_PROPERTIES,$PERF_LARGE_CUSTOMERS,$PERF_LARGE_PROPERTIES,$PERF_LARGE_CUSTOMERS" ]]; then
    large=$((large + 1))
  elif [[ "$kind" == MID && "$declared_props,$declared_cust,$actual_props,$actual_cust" == "$PERF_MID_PROPERTIES,$PERF_MID_CUSTOMERS,$PERF_MID_PROPERTIES,$PERF_MID_CUSTOMERS" ]]; then
    mid=$((mid + 1))
  elif [[ "$kind" == GENERAL && "$expected_general" == 1 &&
          "$declared_props,$declared_cust,$actual_props,$actual_cust" == "1000,1000,1000,1000" ]]; then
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

finish_v115_backfill() {
  local database="$1" status
  psql -X -v ON_ERROR_STOP=1 -d "$database" -c '\timing on' -f "$HEAD_DIR/deploy/db-runtime/backfill-v115.sql" || return 1
  status="$(psql -X -At -v ON_ERROR_STOP=1 -d "$database" -c \
    'SELECT NOT EXISTS (SELECT FROM public.customer_exact_search_row WHERE phone_pair_keys IS NULL)')" || return 1
  [[ "$status" == t ]]
}

has_v116() {
  compgen -G "$HEAD_DIR/src/main/resources/db/migration/V116__*.sql" > /dev/null ||
    [[ -f "$HEAD_DIR/deploy/db-runtime/build-v116.sql" ]]
}

ensure_runtime_roles() {
  psql -X -Atq -v ON_ERROR_STOP=1 -d postgres <<'SQL' || return 1
DO $roles$
DECLARE
  role_name text;
BEGIN
  FOREACH role_name IN ARRAY ARRAY['sairo_member_runtime', 'sairo_operator_runtime'] LOOP
    IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = role_name) THEN
      EXECUTE format('CREATE ROLE %I NOLOGIN', role_name);
    END IF;
  END LOOP;
END
$roles$;
SQL
}

verify_staged_indexes() {
  local database="$1" version="$2" status
  ensure_runtime_roles || return 1
  status="$(psql -X -Atq -v ON_ERROR_STOP=1 -d "$database" \
    -f "$HEAD_DIR/deploy/db-runtime/verify-v${version}.sql")" || return 1
  if [[ "$status" != t ]]; then
    printf '필수 V%s 색인 구조 또는 유효성 검증 실패: %s\n' "$version" "$database" >&2
    return 1
  fi
  printf 'V%s_index_verification|%s|%s\n' "$version" "$database" "$status"
}

build_late_indexes() {
  local database="$1" version
  for version in 117 119; do
    if [[ -f "$HEAD_DIR/deploy/db-runtime/build-v${version}.sql" ]]; then
      psql -X -v ON_ERROR_STOP=1 -d "$database" -c '\timing on' \
        -f "$HEAD_DIR/deploy/db-runtime/build-v${version}.sql" || return 1
      verify_staged_indexes "$database" "$version" || return 1
    fi
  done
}

build_v116_indexes() {
  local database="$1"
  psql -X -v ON_ERROR_STOP=1 -d "$database" -c '\timing on' \
    -f "$HEAD_DIR/deploy/db-runtime/build-v116.sql"
}

finish_staged_search_projections() {
  local database="$1" version file
  for version in 103 107 109 111; do
    psql -X -v ON_ERROR_STOP=1 -v "index_version=$version" -d "$database" \
      -c '\timing on' -f "$HEAD_DIR/deploy/db-runtime/build-customer-search-indexes.sql" || return 1
  done
  for file in backfill-v109.sql backfill-v110.sql reconcile-v112.sql; do
    psql -X -v ON_ERROR_STOP=1 -d "$database" -c '\timing on' -f "$HEAD_DIR/deploy/db-runtime/$file" || return 1
  done
}

migrate_candidate_template() {
  local database="$1"
  shift
  (
    cd "$HEAD_DIR" || exit 1
    env DB_HOST=127.0.0.1 DB_PORT=5432 DB_NAME="$database" DB_SSL_MODE=disable \
      DB_MIGRATOR_USERNAME=postgres DB_MIGRATOR_PASSWORD="" "$@" \
      bash deploy/scripts/run-ci-gradle.sh bootRun --no-daemon --args='--spring.profiles.active=migrate'
  )
}

prepare_candidate_template() {
  local database=sairo_candidate_template migration baseline_version
  local fresh_history=false
  for migration in V101__track_customer_role_relation.sql V114__index_visible_customer_other_role_search.sql; do
    if [[ -f "$BASE_DIR/src/main/resources/db/migration/$migration" ]] &&
        ! cmp -s "$BASE_DIR/src/main/resources/db/migration/$migration" "$HEAD_DIR/src/main/resources/db/migration/$migration"; then
      fresh_history=true
    fi
  done
  if [[ "$fresh_history" == true ]]; then
    baseline_version=$(psql -XAtq -v ON_ERROR_STOP=1 -d sairo -c \
      "SELECT max(version::int) FROM flyway_schema_history WHERE success AND version ~ '^[0-9]+$'") || return 1
    [[ "$baseline_version" =~ ^[1-9][0-9]*$ ]] || return 1
    psql -X -v ON_ERROR_STOP=1 -d postgres -c "CREATE DATABASE $database TEMPLATE template0" || return 1
    migrate_candidate_template "$database" "SPRING_FLYWAY_TARGET=$baseline_version" || return 1
    (
      cd "$BASE_DIR" || exit 1
      SPRING_FLYWAY_ENABLED=false PERF_RESULT_DIR="$RUNNER_TEMP/candidate-seed-result" \
        SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:5432/$database?options=-c%20statement_timeout=20000" \
        ./gradlew perfTest --no-daemon --tests '*ScalePerformanceTest.seed' --tests '*ScalePerformanceTest.finish'
    ) || return 1
    write_seed_counts "$database" > "$PUBLISH/candidate-seed-initial-counts.csv" || return 1
    cmp "$PUBLISH/candidate-seed-initial-counts.csv" "$PUBLISH/seed-counts.csv" || return 1
  else
    psql -X -v ON_ERROR_STOP=1 -d postgres -c "CREATE DATABASE $database TEMPLATE sairo" || return 1
  fi
  migrate_candidate_template "$database" \
    "SPRING_FLYWAY_INIT_SQLS=SET sairo.defer_customer_phone_pair_backfill = 'on'" || return 1
  if [[ -f "$HEAD_DIR/deploy/db-runtime/build-customer-search-indexes.sql" ]]; then
    finish_staged_search_projections "$database" || return 1
  fi
  if [[ -f "$HEAD_DIR/deploy/db-runtime/build-v114.sql" ]]; then
    psql -X -v ON_ERROR_STOP=1 -d "$database" -c '\timing on' -f "$HEAD_DIR/deploy/db-runtime/build-v114.sql" || return 1
    verify_staged_indexes "$database" 114 || return 1
  fi
  finish_v115_backfill "$database" || return 1
  if has_v116; then
    build_v116_indexes "$database" || return 1
    verify_staged_indexes "$database" 116 || return 1
  fi
  build_late_indexes "$database" || return 1
  if [[ "${VACUUM_TEMPLATE:-true}" == true ]]; then
    psql -X -v ON_ERROR_STOP=1 -d "$database" -c 'VACUUM (ANALYZE)' || return 1
  fi
  write_seed_counts "$database" > "$PUBLISH/candidate-seed-counts.csv" || return 1
  cmp "$PUBLISH/candidate-seed-counts.csv" "$PUBLISH/seed-counts.csv" || return 1
}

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
  local sample_dir="$PUBLISH/migration-probe-writes"
  mkdir -p "$sample_dir" || return 1
  printf 'migration,start_epoch_ms,elapsed_ms\n' > "$sample_dir/stages.csv"
  rm -f "$done_flag"
  local table assignment migration stage_start outcome updated
  for table in "${write_tables[@]}"; do
    (
      case "$table" in
        customer)
          assignment="secondary_phone = CASE WHEN secondary_phone = '010-0000-0001'
            THEN '010-0000-0002' ELSE '010-0000-0001' END" ;;
        property)
          assignment="name = CASE WHEN name = '합성 쓰기 시험 1'
            THEN '합성 쓰기 시험 2' ELSE '합성 쓰기 시험 1' END" ;;
        contract) assignment="updated_at = clock_timestamp()" ;;
      esac
      printf 'start_epoch_ms,elapsed_ms,result\n' > "$sample_dir/$table.csv"
      sleep 0.2
      while [[ ! -f "$done_flag" ]]; do
        t0="$(date +%s%3N)"
        if updated="$(psql -XqAt -v ON_ERROR_STOP=1 -d sairo_migration_probe \
            -c "UPDATE public.$table SET $assignment WHERE id = (SELECT min(id) FROM public.$table) RETURNING 1" \
            2>> "$sample_dir/$table-errors.log")" && [[ "$updated" == 1 ]]; then
          outcome=ok
        else
          outcome=error
        fi
        printf '%s,%s,%s\n' "$t0" "$(( $(date +%s%3N) - t0 ))" "$outcome" >> "$sample_dir/$table.csv"
        sleep 0.1
      done
    ) &
    writers+=("$!")
  done
  if (
    for migration in "${fresh[@]}"; do
      printf '적용 %s\n' "$migration"
      stage_start="$(date +%s%3N)"
      {
        printf '\\timing on\n'
        if [[ "$migration" == V107__keep_merge_role_and_coordination_status_counts.sql ||
              "$migration" == V109__cover_exact_property_search_and_customer_preview.sql ||
              "$migration" == V110__project_customer_one_digit_exact_search.sql ||
              "$migration" == V111__index_customer_secondary_contact_match.sql ||
              "$migration" == V114__index_visible_customer_other_role_search.sql ||
              "$migration" == V115__index_customer_exact_phone_pairs.sql ||
              "$migration" == V116__*.sql || "$migration" == V117__*.sql ||
              "$migration" == V119__*.sql ]]; then
          printf "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';\n"
        fi
        cat "$head_dir/$migration"
      } | psql -X -v ON_ERROR_STOP=1 -1 -d sairo_migration_probe -f - || exit 1
      printf '%s,%s,%s\n' "$migration" "$stage_start" "$(( $(date +%s%3N) - stage_start ))" >> "$sample_dir/stages.csv"
      if [[ "$migration" == V114__index_visible_customer_other_role_search.sql &&
            -f "$HEAD_DIR/deploy/db-runtime/build-v114.sql" ]]; then
        stage_start="$(date +%s%3N)"
        psql -X -v ON_ERROR_STOP=1 -d sairo_migration_probe -c '\timing on' \
          -f "$HEAD_DIR/deploy/db-runtime/build-v114.sql" || exit 1
        printf 'V114-concurrent-index-build,%s,%s\n' "$stage_start" "$(( $(date +%s%3N) - stage_start ))" >> "$sample_dir/stages.csv"
      fi
    done
    if [[ -f "$HEAD_DIR/deploy/db-runtime/build-customer-search-indexes.sql" ]]; then
      stage_start="$(date +%s%3N)"
      finish_staged_search_projections sairo_migration_probe || exit 1
      printf 'V107-V112-staged-search,%s,%s\n' "$stage_start" "$(( $(date +%s%3N) - stage_start ))" >> "$sample_dir/stages.csv"
    fi
    if [[ -f "$head_dir/V115__index_customer_exact_phone_pairs.sql" ]]; then
      stage_start="$(date +%s%3N)"
      finish_v115_backfill sairo_migration_probe || exit 1
      printf 'V115-backfill-and-verification,%s,%s\n' "$stage_start" "$(( $(date +%s%3N) - stage_start ))" >> "$sample_dir/stages.csv"
    fi
    if has_v116; then
      stage_start="$(date +%s%3N)"
      build_v116_indexes sairo_migration_probe || exit 1
      printf 'V116-concurrent-index-build,%s,%s\n' "$stage_start" "$(( $(date +%s%3N) - stage_start ))" >> "$sample_dir/stages.csv"
    fi
    stage_start="$(date +%s%3N)"
    build_late_indexes sairo_migration_probe || exit 1
    printf 'V117-concurrent-index-build,%s,%s\n' "$stage_start" "$(( $(date +%s%3N) - stage_start ))" >> "$sample_dir/stages.csv"
  ) > "$RUNNER_TEMP/migration-probe.log" 2>&1; then
    finished="$(date +%s%3N)"
    touch "$done_flag"
    wait "$reader" "${writers[@]}" || true
    blocked_ms="$(cat "$RUNNER_TEMP/migration-probe-blocked.txt" 2>/dev/null || echo '?')"
    {
      printf -- '- 전체 적용 소요: %s ms\n' "$((finished - started))"
      printf -- '- 적용 시작 1초 뒤 시작한 customer 단건 읽기의 대기 포함 소요: %s ms\n' "$blocked_ms"
      for table in "${write_tables[@]}"; do
        if ! awk -F, '$3 == "ok" {print $2}' "$sample_dir/$table.csv" | sort -n |
          awk -v t="$table" '
            { v[NR] = $1 }
            END {
              if (!NR) {
                printf "- 적용 중 %s 단건 수정 표본 없음\n", t
                exit 1
              }
              printf "- 적용 중 %s 단건 수정 %d회, 대기 포함 p50 %d ms, p95 %d ms, 최대 %d ms\n",
                     t, NR, v[int((NR + 1) / 2)], v[int((95 * NR + 99) / 100)], v[NR]
            }'; then
          probe_failed=1
        fi
        local errors
        errors="$(awk -F, '$3 == "error" {count++} END {print count+0}' "$sample_dir/$table.csv")"
        if (( errors > 0 )); then
          printf -- '- 적용 중 %s 단건 수정 실패 %d회\n' "$table" "$errors"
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
      grep -E '^(적용 |Time:|ALTER|UPDATE|CREATE|REVOKE|ANALYZE|COMMENT|DO$|VACUUM$)' "$RUNNER_TEMP/migration-probe.log"
      printf '```\n'
    } >> "$out"
  else
    touch "$done_flag"
    wait "$reader" "${writers[@]}" || true
    { printf -- '- 적용 실패\n\n```\n'; tail -20 "$RUNNER_TEMP/migration-probe.log"; printf '```\n'; } >> "$out"
    probe_failed=1
  fi
  cp "$RUNNER_TEMP/migration-probe.log" "$PUBLISH/migration-probe-full.log" || probe_failed=1
  psql -X -d postgres -c "DROP DATABASE sairo_migration_probe" >/dev/null || true
  if (( probe_failed )); then
    printf -- '- 판정: 실패(적용 실패 또는 표본 누락·오류)\n' >> "$out"
  fi
  cat "$out" >> "$GITHUB_STEP_SUMMARY" || true
  return "$probe_failed"
}
cap_root=""
cpu_cap="${CPU_CAP_PERCENT:-0}"
if [[ ! "$cpu_cap" =~ ^(0|[1-9][0-9]{0,2})$ ]]; then
  echo "잘못된 CPU 상한: $cpu_cap" >&2
  exit 1
fi
if (( cpu_cap > 0 )); then
  cap_root="/sys/fs/cgroup/sairoperf.slice"
  app_cgroup="$cap_root/app"
  sudo systemctl set-property --runtime sairoperf.slice "CPUQuota=${cpu_cap}%" CPUQuotaPeriodSec=100ms || exit 1
  sudo mkdir "$app_cgroup" || exit 1
  quota="$((cpu_cap * 1000)) 100000"
  [[ "$(cat "$cap_root/cpu.max")" == "$quota" ]] || exit 1
  postgres_pid="$(docker inspect -f '{{.State.Pid}}' pgcontainer)" || exit 1
  redis_pid="$(docker inspect -f '{{.State.Pid}}' sairo-perf-redis)" || exit 1
  [[ "$postgres_pid" =~ ^[1-9][0-9]*$ && "$redis_pid" =~ ^[1-9][0-9]*$ ]] || exit 1
  for pid in "$postgres_pid" "$redis_pid"; do
    grep -q '^0::/sairoperf[.]slice/' "/proc/$pid/cgroup" || exit 1
  done
  echo "$$" | sudo tee "$app_cgroup/cgroup.procs" >/dev/null || exit 1
  grep -qxF '0::/sairoperf.slice/app' "/proc/$$/cgroup" || exit 1
  export PERF_CPU_CGROUP="$cap_root" PERF_CPU_REDIS_PID="$redis_pid"
  printf 'CPU 상한 %s%% (cgroup cpu.max %s, PG PID %s, Redis PID %s)\n' \
    "$cpu_cap" "$quota" "$postgres_pid" "$redis_pid" >> "$PUBLISH/environment.txt"
fi
status=0
if [[ "$import_trace" == true ]]; then
  printf '단일 후보 반입 경합 진단: 실제 비동기 1만 행 저장, 구간별 SQL 통계·JFR·JDBC.\n' >> "$PUBLISH/environment.txt"
elif [[ "$PERF_COLD_REQUEST_TRACE" == true ]]; then
  printf '단일 후보 단계 계측 진단: 초기 JDBC·서블릿·JIT만 판독. 배포 이행 계측은 별도 실행.\n' >> "$PUBLISH/environment.txt"
elif [[ "$focused_candidate" == true ]]; then
  printf '별도 V93 운영형 리허설에서 마이그레이션 지연을 검증. 현재 집중 실행은 후보 업무 성능을 측정.\n' >> "$PUBLISH/environment.txt"
else
  probe_new_migrations || status=1
fi
candidate_template=sairo
if [[ -f "$HEAD_DIR/src/main/resources/db/migration/V115__index_customer_exact_phone_pairs.sql" ]]; then
  stamp "후보 템플릿 이행 시작"
  prepare_candidate_template > "$PUBLISH/candidate-template-migration.log" 2>&1 || {
    tail -80 "$PUBLISH/candidate-template-migration.log" >&2
    exit 1
  }
  stamp "후보 템플릿 이행 끝"
  candidate_template=sairo_candidate_template
fi

{
  printf '## df -h\n'
  df -h || true
  printf '\n## 데이터베이스 크기\n'
  psql -X -At -d postgres -c "SELECT datname || '|' || pg_size_pretty(pg_database_size(datname)) FROM pg_database ORDER BY datname" || true
} > "$PUBLISH/disk-after-setup.txt" 2>&1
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
  if [[ "$variant" == "a" || "$variant" == "c" || "$variant" == "e" || "$variant" == "f" || "$variant" == "g" || "$variant" == "w" ]]; then
    dir="$BASE_DIR"
    sha="$BASE_SHA"
    export SAIRO_WARMUP_ENABLED="${WARMUP_BASE:-true}"
  else
    dir="$HEAD_DIR"
    sha="$(git -C "$HEAD_DIR" rev-parse HEAD)"
    export SAIRO_WARMUP_ENABLED="${WARMUP_HEAD:-true}"
  fi
  export PERF_BASELINE_PREVIEW_CAPTURE=false
  if [[ "$variant" == a && "$PERF_ENFORCE" == true ]]; then
    export PERF_BASELINE_PREVIEW_CAPTURE=true
  fi
  export PERF_IMPORT_RECORDER=false
  if [[ "$variant" == "c" || "$variant" == "d" ]]; then
    export PERF_IMPORT_RECORDER=true
  fi
  template=sairo
  if [[ "$dir" == "$HEAD_DIR" ]]; then
    template="$candidate_template"
  fi
  trial_database="sairo_trial_${index}"
  psql -X -v ON_ERROR_STOP=1 -d postgres \
    -c "CREATE DATABASE $trial_database TEMPLATE $template" || exit 1
  result="$PUBLISH/${index}-${variant}"
  mkdir -p "$result"
  printf '%s\n' "$sha" > "$result/sha.txt"
  printf '%s\n' "$SAIRO_WARMUP_ENABLED" > "$result/warmup-enabled.txt"
  if [[ "$dir" == "$HEAD_DIR" ]] && has_v116; then
    verify_staged_indexes "$trial_database" 116 > "$result/v116-index-verification.txt" || exit 1
  fi
  if [[ "$dir" == "$HEAD_DIR" ]]; then
    for late_version in 117 119; do
      if [[ -f "$HEAD_DIR/deploy/db-runtime/verify-v${late_version}.sql" ]]; then
        verify_staged_indexes "$trial_database" "$late_version" > "$result/v${late_version}-index-verification.txt" || exit 1
      fi
    done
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
  if [[ -n "${PERF_COLD_RESET_SCRIPT:-}" ]]; then
    export PERF_COLD_DATABASE="sairo_trial_${index}"
    psql -X -v ON_ERROR_STOP=1 -d "$PERF_COLD_DATABASE" -c 'CREATE EXTENSION pg_buffercache' || exit 1
  fi
  if [[ "$PERF_COLD_QUERY_PLANS" == true ]]; then
    psql -X -v ON_ERROR_STOP=1 -d postgres > "$result/cold-plan-settings.txt" <<'SQL' || exit 1
ALTER SYSTEM SET auto_explain.log_min_duration = '100ms';
ALTER SYSTEM SET auto_explain.log_analyze = on;
ALTER SYSTEM SET auto_explain.log_buffers = on;
ALTER SYSTEM SET auto_explain.log_timing = off;
ALTER SYSTEM SET auto_explain.log_nested_statements = off;
ALTER SYSTEM SET auto_explain.log_parameter_max_length = 0;
ALTER SYSTEM SET auto_explain.log_format = 'json';
ALTER SYSTEM SET log_parameter_max_length = 0;
ALTER SYSTEM SET log_parameter_max_length_on_error = 0;
ALTER SYSTEM SET track_io_timing = on;
SELECT pg_reload_conf();
SQL
  fi
  if [[ "$TRIAL_ORDER" == probe-plan-b || ( "$TRIAL_ORDER" == io-plan-b && "$index" == 1 ) ]]; then
    psql -X -v ON_ERROR_STOP=1 -d postgres \
      -c "ALTER SYSTEM SET auto_explain.log_min_duration = '5ms'" \
      -c 'SELECT pg_reload_conf()' > "$result/probe-plan-settings.txt" || exit 1
  fi
  if [[ "$TRIAL_ORDER" == io-plan-b ]]; then
    io_value="${IO_VALUES[$((index - 1))]}"
    psql -X -v ON_ERROR_STOP=1 -d postgres \
      -c "ALTER SYSTEM SET effective_io_concurrency = ${io_value}" \
      -c 'SELECT pg_reload_conf()' > "$result/io-setting.txt" || exit 1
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
  if [[ "$variant" == "j" || "$variant" == "k" ]]; then
    psql -X -v ON_ERROR_STOP=1 -d "$trial_database" <<'SQL' > "$result/recent-cover-index.txt" || exit 1
\timing on
SET statement_timeout = '5min';
CREATE INDEX perf_customer_recent_visible_cover
    ON public.customer (office_id, updated_at DESC, id DESC)
    INCLUDE (name, phone, secondary_phone) WHERE deleted_at IS NULL;
SELECT pg_relation_size('public.perf_customer_recent_visible_cover') AS index_bytes;
SELECT indisvalid FROM pg_index WHERE indexrelid = 'public.perf_customer_recent_visible_cover'::regclass;
SQL
  fi
  if [[ "$variant" == "k" ]]; then
    psql -X -v ON_ERROR_STOP=1 -d "$trial_database" <<'SQL' > "$result/phone-count-index.txt" || exit 1
\timing on
SET statement_timeout = '5min';
CREATE INDEX perf_customer_active_phone_pair_count
    ON public.customer_exact_phone_pair (office_id, pair)
    WHERE NOT archived AND NOT merged_member;
SELECT pg_relation_size('public.perf_customer_active_phone_pair_count') AS index_bytes;
SELECT indisvalid FROM pg_index WHERE indexrelid = 'public.perf_customer_active_phone_pair_count'::regclass;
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
  if [[ "$PERF_COLD_REQUEST_TRACE" == true || "$DIAGNOSTICS" == true ]]; then
    export PERF_JVM_ARGS="-XX:StartFlightRecording=filename=$result/profile.jfr,settings=profile,dumponexit=true -Xlog:gc:file=$result/gc.log:time,uptime"
  fi
  if [[ "$DIAGNOSTICS" == "true" || "$import_trace" == true ]]; then
    export PERF_PGSS=true
    psql -X -v ON_ERROR_STOP=1 -d "sairo_trial_${index}" -c 'CREATE EXTENSION IF NOT EXISTS pg_stat_statements' > /dev/null || exit 1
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
        psql -X -At -F, -d "sairo_trial_${index}" -c "
          SELECT (extract(epoch FROM clock_timestamp()) * 1000)::bigint,
                 m.n_pending_pages, m.n_pending_tuples
          FROM gin_metapage_info(get_raw_page('ix_customer_name_trgm', 0)) m
        " >> "$result/gin-pending.csv" 2>> "$result/gin-pending.errors"
        sleep 1
      done
    ) &
    pending_sampler=$!
  fi
  cpu_args=("$result/cpu.csv")
  if [[ "$PERF_COLD_REQUEST_TRACE" == true && -n "$cap_root" ]]; then
    cpu_args+=("$cap_root/cpu.stat" "$result/cpu-cgroup.csv")
  fi
  python3 "$HEAD_DIR/.github/scripts/cpu_sampler.py" "${cpu_args[@]}" &
  sampler=$!
  started="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  stamp "시도 시작 index=$index variant=$variant"
  code=0
  jvm_log_options=""
  if [[ "$TRIAL_ORDER" == probe-plan-b ]]; then
    jvm_log_options="-Xlog:gc*,safepoint:file=$result/jvm-gc-%p.log:time,uptime,level,tags"
    jvm_log_options+=" -Xlog:jit+compilation=debug:file=$result/jvm-jit-%p.log:uptime"
    jvm_log_options+=" -Xlog:class+load=info:file=$result/jvm-classload-%p.log:uptime"
  fi
  (cd "$dir" && JAVA_TOOL_OPTIONS="$jvm_log_options" ./gradlew perfTest --no-daemon \
    --tests '*ScalePerformanceTest.seed' --tests '*ScalePerformanceTest.mixedActiveUsers' \
    --tests '*ScalePerformanceTest.finish') || code=$?
  stamp "시도 끝 index=$index variant=$variant code=$code"
  kill "$sampler" 2>/dev/null || true
  wait "$sampler" 2>/dev/null || true
  if [[ -n "${pending_sampler:-}" ]]; then
    kill "$pending_sampler" 2>/dev/null || true
    wait "$pending_sampler" 2>/dev/null || true
    unset pending_sampler
    if [[ ! -s "$result/gin-pending.csv" || -s "$result/gin-pending.errors" ]]; then
      printf 'GIN 대기 목록의 진단 표본에 오류가 있습니다. %s\n' "$result" >> "$GITHUB_STEP_SUMMARY"
      status=1
    fi
  fi
  printf '%s\n' "$code" > "$result/exit-code.txt"
  if [[ "$TRIAL_ORDER" == probe-plan-b || ( "$TRIAL_ORDER" == io-plan-b && "$index" == 1 ) ]]; then
    timeout 1200 psql -X -d "$trial_database" > "$result/plan-probe.txt" 2>&1 <<'PROBE_SQL' || true
\set ON_ERROR_STOP off
\set QUIET on
\pset pager off
\timing off
\echo '#### 0. 환경'
SELECT version();
SELECT name, setting FROM pg_settings
WHERE name IN ('shared_buffers', 'effective_io_concurrency', 'random_page_cost', 'work_mem',
               'max_parallel_workers_per_gather', 'jit') ORDER BY name;
CREATE EXTENSION IF NOT EXISTS pgstattuple;
SELECT o AS probe_office FROM (
    SELECT office_id AS o FROM public.customer GROUP BY office_id ORDER BY count(*) DESC LIMIT 1) t \gset
SELECT :probe_office AS 가장_큰_사무소;
SELECT office_id, count(*) AS customers FROM public.customer GROUP BY office_id ORDER BY count(*) DESC LIMIT 4;

\echo '#### 1. 크기와 밀도'
SELECT c.relname, c.relkind, c.relpages, c.reltuples::bigint AS reltuples,
       pg_relation_size(c.oid) AS bytes,
       CASE WHEN c.relpages > 0 THEN round(c.reltuples::numeric / c.relpages, 1) END AS 행_또는_항목_블록당
FROM pg_class c
WHERE c.relname IN ('customer', 'customer_exact_search_row', 'customer_exact_phone_pair',
                    'ix_customer_without_role_relation', 'ix_customer_without_role_relation_count', 'ix_customer_exact_search_scope',
                    'ix_customer_exact_visible_name_trgm', 'ix_customer_office_updated_active',
                    'ix_customer_office_visible_cover', 'ix_customer_exact_phone_pair_active')
ORDER BY c.relname;
SELECT 'ix_customer_without_role_relation' AS index_name, * FROM pgstatindex('public.ix_customer_without_role_relation');
SELECT 'ix_customer_exact_search_scope' AS index_name, * FROM pgstatindex('public.ix_customer_exact_search_scope');
SELECT 'customer' AS table_name, * FROM pgstattuple_approx('public.customer');
SELECT 'customer_exact_search_row' AS table_name, * FROM pgstattuple_approx('public.customer_exact_search_row');
SELECT count(*) AS 관계없는_활성_전체, count(*) FILTER (WHERE office_id = :probe_office) AS 큰_사무소
FROM public.customer WHERE NOT has_role_relation AND deleted_at IS NULL;
SELECT round(avg(pg_column_size(name)), 1) AS name_bytes, round(avg(pg_column_size(phone)), 1) AS phone_bytes,
       round(avg(pg_column_size(secondary_phone)), 1) AS secondary_bytes,
       round(avg(pg_column_size(c.*)), 1) AS customer_row_bytes
FROM public.customer c WHERE office_id = :probe_office;
SELECT round(avg(pg_column_size(r.*)), 1) AS exact_row_bytes FROM public.customer_exact_search_row r
WHERE office_id = :probe_office;
SELECT relallvisible, relpages FROM pg_class WHERE relname IN ('customer', 'customer_exact_search_row');

\echo '#### 2. 쿼리 1: 관계 없는 활성 고객 20,001개 탐침 (현행)'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
SELECT count(*) FROM (SELECT 1 FROM public.customer c
    WHERE c.office_id = :probe_office AND NOT c.has_role_relation AND c.deleted_at IS NULL LIMIT 20001) without_relation;

\echo '#### 3. 쿼리 2: 한 자리 정확 건수 (현행)'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
SELECT count(*) FROM public.customer_exact_search_row c
WHERE c.office_id = :probe_office AND c.archived = false AND NOT c.merged_member
  AND ((c.phone_digit_bits & 2) <> 0 OR c.name_folded LIKE '%가상고객 1%' ESCAPE '\');

\echo '#### 4. 요약 변경분 표와 요약 일치 (시도 직후, 따뜻한 상태)'
SELECT pg_relation_size('public.customer_summary_delta') / 8192 AS delta_pages,
       (SELECT count(*) FROM public.customer_summary_delta) AS delta_rows,
       s.n_dead_tup AS delta_dead
FROM pg_stat_user_tables s WHERE s.relname = 'customer_summary_delta';
SELECT c.active_count, c.no_relation_count,
       c.active_count + coalesce((SELECT sum(active_delta) FROM public.customer_summary_delta WHERE office_id = :probe_office), 0) AS 요약_활성,
       c.no_relation_count + coalesce((SELECT sum(no_relation_delta) FROM public.customer_summary_delta WHERE office_id = :probe_office), 0) AS 요약_관계없음,
       (SELECT count(*) FROM public.customer WHERE office_id = :probe_office AND deleted_at IS NULL) AS 실제_활성,
       (SELECT count(*) FROM public.customer WHERE office_id = :probe_office AND deleted_at IS NULL AND NOT has_role_relation) AS 실제_관계없음
FROM public.customer_summary_count c WHERE c.office_id = :probe_office;
SELECT valid FROM public.customer_summary_state;
\echo '#### 5. 색인 크기와 밀도 (V117)'
SELECT c.relname, c.relpages, c.reltuples::bigint, pg_relation_size(c.oid) AS bytes
FROM pg_class c WHERE c.relname IN ('ix_customer_without_role_relation_count') ORDER BY 1;
SELECT 'ix_customer_without_role_relation_count' AS index_name, * FROM pgstatindex('public.ix_customer_without_role_relation_count');
\echo '#### 끝'
PROBE_SQL
    probe_office="$(psql -X -Atq -d "$trial_database" -c "SELECT office_id FROM public.customer GROUP BY office_id ORDER BY count(*) DESC LIMIT 1")"
    run_cold_probe() {
      local name="$1" cold_dir="$result/cold-$1"
      mkdir -p "$cold_dir"
      if ! PERF_RESULT_DIR="$cold_dir" bash "$HEAD_DIR/.github/scripts/cold_overlap_database.sh" > "$cold_dir/reset.log" 2>&1; then
        printf '냉기 준비 실패: %s\n' "$name" >> "$result/cold-probe-failures.txt"
        return 0
      fi
      cat > "$cold_dir/query.sql"
      timeout 900 psql -X -d "$trial_database" -v ON_ERROR_STOP=0 -v "probe_office=$probe_office" \
        -f "$cold_dir/query.sql" > "$cold_dir/result.txt" 2>&1 || true
    }
    run_cold_probe summary-read <<'COLD_SQL'
\timing on
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING ON, SUMMARY ON)
SELECT CASE WHEN (SELECT valid FROM public.customer_summary_state)
       THEN GREATEST(0, LEAST(20001,
            (SELECT coalesce(max(s.no_relation_count), 0) FROM public.customer_summary_count s WHERE s.office_id = :probe_office)
          + (SELECT coalesce(sum(d.no_relation_delta), 0) FROM public.customer_summary_delta d WHERE d.office_id = :probe_office)))
       ELSE 0 END;
COLD_SQL
    run_cold_probe unfinished-probe <<'COLD_SQL'
\timing on
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING ON, SUMMARY ON)
SELECT count(*) FROM (SELECT 1 FROM public.customer c
    WHERE c.office_id = :probe_office AND NOT c.has_role_relation AND c.deleted_at IS NULL LIMIT 20001) without_relation;
COLD_SQL
    run_cold_probe exact-default <<'COLD_SQL'
\timing on
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING ON, SUMMARY ON)
SELECT count(*) FROM public.customer_exact_search_row c
WHERE c.office_id = :probe_office AND c.archived = false AND NOT c.merged_member
  AND ((c.phone_digit_bits & 2) <> 0 OR c.name_folded LIKE '%가상고객 1%' ESCAPE '\');
COLD_SQL
    run_cold_probe exact-capped <<'COLD_SQL'
\timing on
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING ON, SUMMARY ON)
SELECT count(*) FROM (SELECT 1 FROM public.customer_exact_search_row c
WHERE c.office_id = :probe_office AND c.archived = false AND NOT c.merged_member
  AND ((c.phone_digit_bits & 2) <> 0 OR c.name_folded LIKE '%가상고객 1%' ESCAPE '\') LIMIT 20001) capped;
COLD_SQL
    run_cold_probe customer-keyword-few <<'COLD_SQL'
\timing on
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING ON, SUMMARY ON)
SELECT c.id FROM public.customer c
WHERE c.office_id = :probe_office
  AND NOT EXISTS (SELECT 1 FROM public.customer_merge_log l WHERE l.merged_customer_id = c.id)
  AND c.deleted_at IS NULL
  AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\'
       OR regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') LIKE '%19999%'
       OR regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') LIKE '%19999%')
LIMIT 5001;
COLD_SQL
    run_cold_probe customer-first-get-exact <<'COLD_SQL'
\timing on
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING ON, SUMMARY ON)
SELECT count(*) FROM public.customer c
WHERE c.office_id = :probe_office AND c.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM public.customer_merge_log l WHERE l.merged_customer_id = c.id);
COLD_SQL
    run_cold_probe customer-first-get-bounded <<'COLD_SQL'
\timing on
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING ON, SUMMARY ON)
SELECT count(*) FROM (SELECT 1 FROM public.customer c
WHERE c.office_id = :probe_office AND c.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM public.customer_merge_log l WHERE l.merged_customer_id = c.id)
LIMIT 10001) capped;
COLD_SQL
    run_cold_probe v119-index-sizes <<'COLD_SQL'
\timing on
SELECT c.relname, c.relpages, c.reltuples::bigint, pg_relation_size(c.oid) AS bytes, i.indisvalid, i.indisready
FROM pg_class c JOIN pg_index i ON i.indexrelid = c.oid
WHERE c.relname IN ('ix_customer_office_created_active', 'ix_customer_office_created_archived',
                    'ix_property_office_created_active', 'ix_property_office_created_archived') ORDER BY 1;
COLD_SQL
    property_slice_sql=$(cat <<'COLD_SQL'
\timing on
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING ON, SUMMARY ON)
WITH recent AS MATERIALIZED (
    SELECT p.id, p.updated_at, p.name, p.address FROM public.property p
    WHERE p.office_id = :probe_office AND p.deleted_at IS NULL ORDER BY p.updated_at DESC, p.id DESC LIMIT 256
)
SELECT ARRAY(
    SELECT p.id FROM recent p
    WHERE (lower(p.name) LIKE '%없는매물%' ESCAPE '\' OR lower(coalesce(p.address, '')) LIKE '%없는매물%' ESCAPE '\') OR EXISTS (
        SELECT 1 FROM public.property_owner_occupant oo
        WHERE oo.property_id = p.id AND oo.office_id = :probe_office
          AND (EXISTS (SELECT 1 FROM public.customer cu WHERE cu.id = oo.customer_id AND cu.office_id = :probe_office AND lower(cu.name) LIKE '%없는매물%' ESCAPE '\')
            OR EXISTS (SELECT 1 FROM public.customer_merge_log ml JOIN public.customer cu ON cu.id = ml.merged_customer_id
                       WHERE ml.primary_customer_id = oo.customer_id AND cu.office_id = :probe_office AND lower(cu.name) LIKE '%없는매물%' ESCAPE '\')))
    ORDER BY p.updated_at DESC, p.id DESC LIMIT 25 OFFSET 0) AS ids;
COLD_SQL
)
    printf '%s\n' "$property_slice_sql" | run_cold_probe property-slice
  fi
  if [[ -n "$cap_root" ]]; then
    cat "$cap_root/cpu.stat" > "$result/cpu-cap.stat"
  fi
  if [[ "$PERF_COLD_EDGE_ONLY" == true ]]; then
    printf '냉기 전용 진단이라 구간 판정 표가 없어 구간 표본 검사를 적용하지 않습니다.\n' > "$result/phase-skipped.txt"
    : > "$result/phase-misses.txt"
  else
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
    }' "$result/summary.md" > "$result/phase-misses.txt" || status=1
    if [[ -s "$result/phase-misses.txt" ]]; then
      cat "$result/phase-misses.txt" >> "$GITHUB_STEP_SUMMARY"
      status=1
    fi
  fi
  if [[ "$PERF_COLD_QUERY_PLANS" == true ]]; then
    docker logs --since "$started" pgcontainer > "$result/cold-postgres-plans.log" 2>&1 || status=1
    if ! grep -q '"Plan":' "$result/cold-postgres-plans.log"; then
      echo "냉기 계획 진단에서 실행계획 표본이 없습니다." >> "$GITHUB_STEP_SUMMARY"
      status=1
    fi
  fi
  if [[ "$import_trace" == true ]]; then
    for evidence in mixed-import-stages.csv profile.jfr cold-request-jdbc.csv pgss-pre-import.csv pgss-post-import-remainder.csv; do
      if [[ ! -s "$result/$evidence" ]]; then
        printf '반입 경합 진단 원본이 없습니다: %s\n' "$evidence" >> "$GITHUB_STEP_SUMMARY"
        status=1
      fi
    done
  fi
  if [[ "$DIAGNOSTICS" == "true" ]]; then
    docker logs --since "$started" pgcontainer > "$result/postgres.log" 2>&1 || true
    stages="$result/mixed-import-stages.csv"
    if [[ ! -s "$stages" ]]; then
      stages="$result/mixed-import-partial-stages.csv"
    fi
    if [[ -s "$result/profile.jfr" ]] && [[ -s "$stages" ]]; then
      if python3 "$HEAD_DIR/.github/scripts/jfr_hot.py" "$result/profile.jfr" "$stages" > "$result/jfr-hot.txt" 2>&1; then
        rm -f "$result/profile.jfr"
      else
        status=1
      fi
    fi
  fi
  psql -X -d postgres -c "SELECT pg_size_pretty(pg_database_size('sairo_trial_${index}'))" > "$result/dbsize.txt" || true
  df -h > "$result/disk-usage.txt" 2>&1 || true
  if (( code != 0 )); then
    status=1
  fi
  if [[ "$PERF_COLD_EDGE_ONLY" != true && ! -s "$result/mixed-http-timeline.csv" ]]; then
    status=1
  fi
  if ! psql -X -v ON_ERROR_STOP=1 -d postgres -c "DROP DATABASE $trial_database WITH (FORCE)"; then
    status=1
  fi
done

fingerprint_mismatches() {
  awk -F'|' -v base="$BASE_SHA" '
    NR == FNR {
      key[FNR] = $1 "|" $2 "|" $3
      if (NF != 7 || seen[key[FNR]]++) bad++
      row[FNR] = key[FNR] "|" $4 "|" $5 "|" $6
      ok[FNR] = ($4 == "200")
      known_error = (base == "bf0dd3e94e9def484b380b3fc7ebe85565f64177" &&
                     $1 == "SLICE createdAt,desc" && $2 == "가상고객 12" &&
                     ($3 == "0" || $3 == "3" || $3 == "40") && $4 == "500")
      if (!ok[FNR] && !known_error) bad++
      next
    }
    {
      if (NF != 7 || $4 != "200" || $1 "|" $2 "|" $3 != key[FNR]) bad++
      else if (ok[FNR] && $1 "|" $2 "|" $3 "|" $4 "|" $5 "|" $6 != row[FNR]) bad++
    }
    END { print bad + 0 }' "$PUBLISH/legacy-fingerprint-a.txt" "$PUBLISH/legacy-fingerprint-b.txt"
}

if [[ "$focused_candidate" == true ]]; then
  printf '이 후보 1회 시험은 최종 분포의 A/B 증빙에 포함하지 않습니다.\n' >> "$GITHUB_STEP_SUMMARY"
  exit "$status"
fi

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
  unset PERF_JVM_ARGS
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

python3 "$HEAD_DIR/.github/scripts/overlap_compare.py" "$PUBLISH" > "$PUBLISH/compare.md" || true
cat "$PUBLISH/compare.md" >> "$GITHUB_STEP_SUMMARY" || true
exit "$status"
