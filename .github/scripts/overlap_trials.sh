#!/usr/bin/env bash
set -uo pipefail

HEAD_DIR="$GITHUB_WORKSPACE"
BASE_DIR="$RUNNER_TEMP/base-source"
PUBLISH="$GITHUB_WORKSPACE/publish"
mkdir -p "$PUBLISH"
export PGHOST=127.0.0.1 PGPORT=5432 PGUSER=postgres PGPASSWORD=""
large_rows="${LARGE_ROWS:-200000}"
if [[ ! "$large_rows" =~ ^([1-9][0-9]{0,5}|1000000)$ ]]; then
  echo '대형 사무소 행 수는 1에서 100만 사이여야 합니다.' >&2
  exit 1
fi

{
  printf 'CPU %s\n' "$(nproc)"
  printf 'Large office properties and customers: %s each\n' "$large_rows"
  free -m
  psql -X -At -d postgres -c 'select version()'
} > "$PUBLISH/environment.txt"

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
export PERF_LARGE_PROPERTIES="$large_rows" PERF_LARGE_CUSTOMERS="$large_rows"
export PERF_MID_OFFICES=10 PERF_MID_PROPERTIES=10000 PERF_MID_CUSTOMERS=10000
export PERF_ITERATIONS="$ITERATIONS" PERF_MIXED_USERS="$USERS" PERF_MIXED_HTTP=true
export PERF_ENFORCE=false PERF_MIXED_IMPORT=true PERF_IMPORT_ROWS="$IMPORT_ROWS"
export PERF_OVERLAP_ENFORCE=false
export SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/sairo?options=-c%20statement_timeout=20000'
export SPRING_APPLICATION_JSON='{"sairo":{"launch":{"customer-intake":true}}}'

git fetch --no-tags --depth=1 origin "$BASE_SHA"
git worktree add --detach "$BASE_DIR" HEAD
HEAD_SHA="$(git -C "$HEAD_DIR" rev-parse HEAD)"
(cd "$BASE_DIR" && git rm -rq src/main src/test && git checkout "$BASE_SHA" -- src/main src/test \
  && git checkout "$HEAD_SHA" -- src/test/java/com/sairo/be/perf src/test/resources/perf)

export PERF_RESULT_DIR="$RUNNER_TEMP/seed-result"
(cd "$BASE_DIR" && ./gradlew perfTest --no-daemon \
  --tests '*ScalePerformanceTest.seed' --tests '*ScalePerformanceTest.finish') || exit 1
if [[ "${VACUUM_TEMPLATE:-true}" == "true" ]]; then
  psql -X -v ON_ERROR_STOP=1 -d sairo -c 'VACUUM (ANALYZE)'
fi

IFS=',' read -ra ORDER <<< "$TRIAL_ORDER"
for i in "${!ORDER[@]}"; do
  psql -X -v ON_ERROR_STOP=1 -d postgres -c "CREATE DATABASE sairo_trial_$((i + 1)) TEMPLATE sairo"
done

status=0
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
  if [[ "$variant" == "a" || "$variant" == "c" || "$variant" == "e" || "$variant" == "f" || "$variant" == "g" || "$variant" == "i" || "$variant" == "w" ]]; then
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
  if [[ "$variant" == "i" ]]; then
    psql -X -v ON_ERROR_STOP=1 -d "sairo_trial_${index}" <<'SQL' || exit 1
CREATE INDEX ix_perf_customer_active_search_values ON public.customer (office_id, id)
    INCLUDE (name, phone, secondary_phone) WHERE deleted_at IS NULL;
ANALYZE public.customer;
SQL
    psql -X -At -v ON_ERROR_STOP=1 -d "sairo_trial_${index}" \
      -c "SELECT pg_relation_size('public.ix_perf_customer_active_search_values')" \
      > "$result/cover-index-bytes.txt" || exit 1
  fi
  printf '%s\n' "$sha" > "$result/sha.txt"
  export PERF_RESULT_DIR="$result"
  export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:5432/sairo_trial_${index}?options=-c%20statement_timeout=20000"
  export SPRING_APPLICATION_JSON
  printf -v SPRING_APPLICATION_JSON '{"sairo":{"launch":{"customer-intake":true}},"spring":{"data":{"redis":{"database":%d}}}}' "$index"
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
  python3 "$HEAD_DIR/.github/scripts/cpu_sampler.py" "$result/cpu.csv" &
  sampler=$!
  started="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  code=0
  (cd "$dir" && ./gradlew perfTest --no-daemon \
    --tests '*ScalePerformanceTest.seed' --tests '*ScalePerformanceTest.mixedActiveUsers' \
    --tests '*ScalePerformanceTest.finish') || code=$?
  kill "$sampler" 2>/dev/null || true
  wait "$sampler" 2>/dev/null || true
  if [[ -n "${pending_sampler:-}" ]]; then
    kill "$pending_sampler" 2>/dev/null || true
    wait "$pending_sampler" 2>/dev/null || true
    unset pending_sampler
  fi
  printf '%s\n' "$code" > "$result/exit-code.txt"
  if [[ "$DIAGNOSTICS" == "true" ]]; then
    docker logs --since "$started" pgcontainer > "$result/postgres.log" 2>&1 || true
    if [[ -s "$result/profile.jfr" ]] && [[ -s "$result/mixed-import-stages.csv" ]]; then
      python3 "$HEAD_DIR/.github/scripts/jfr_hot.py" "$result/profile.jfr" "$result/mixed-import-stages.csv" > "$result/jfr-hot.txt" 2>&1 || true
      rm -f "$result/profile.jfr"
    fi
  fi
  psql -X -d postgres -c "SELECT pg_size_pretty(pg_database_size('sairo_trial_${index}'))" > "$result/dbsize.txt" || true
  if [[ ! -s "$result/mixed-http-timeline.csv" ]]; then
    status=1
  fi
done

python3 "$HEAD_DIR/.github/scripts/overlap_compare.py" "$PUBLISH" > "$PUBLISH/compare.md" || true
cat "$PUBLISH/compare.md" >> "$GITHUB_STEP_SUMMARY" || true
exit "$status"
