TASK_DIR="$RUNNER_TEMP/before-source"
TASK_RESULT="$PUBLISH/task-sizes"
declare -A TASK_DB=([s]=sairo_trial_1 [m]=sairo_trial_2 [n]=sairo_trial_3)
declare -A TASK_DIRS=([s]="$BASE_DIR" [m]="$TASK_DIR" [n]="$HEAD_DIR")

task_psql() {
  psql -X -v ON_ERROR_STOP=1 -v isolated_perf=1 -d "$@"
}
task_run() {
  local variant="$1" test="$2" options="$3" result="$4"
  export PERF_TASK_VARIANT="$variant" PERF_RESULT_DIR="$result"
  export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:5432/${TASK_DB[$variant]}?options=$options&sslmode=require"
  (cd "${TASK_DIRS[$variant]}" && ./gradlew perfTest --no-daemon --tests "*TaskSizeProbeTest.$test")
}

prepare_task_sizes() {
  mkdir -p "$TASK_RESULT"
  export PERF_MAX_HEAP=640m PERF_PRODUCTION_RUNTIME=true PERF_JVM_ARGS="-XX:+ExitOnOutOfMemoryError"
  export SPRING_APPLICATION_JSON='{"sairo":{"launch":{"customer-intake":true},"privacy":{"subprocessing-consent":{"enabled":true,"customer-email-gate":true,"launch-guard":true,"post-grace-policy":"RESTRICT_NEW_CUSTOMER_DATA_WRITES","grace-ends-on":"2026-01-01","effective-on":"2026-01-01"}}},"spring":{"data":{"redis":{"database":1}}}}'
  git fetch --no-tags --depth=1 origin "$TASK_BEFORE_SHA" || return 1
  git worktree add --detach "$TASK_DIR" HEAD || return 1
  (cd "$TASK_DIR" && git rm -rq src/main src/test && git checkout "$TASK_BEFORE_SHA" -- src/main src/test \
    && git checkout HEAD -- src/test/java/com/sairo/be/perf src/test/resources/perf) || return 1
  (cd "$TASK_DIR" && bash "$HEAD_DIR/deploy/scripts/run-ci-gradle.sh" testClasses --no-daemon) || return 1
  printf 's %s\nm %s\nn %s\n' "$BASE_SHA" "$TASK_BEFORE_SHA" "$HEAD_SHA" > "$TASK_RESULT/sources.txt"
  task_psql sairo -f "$HEAD_DIR/src/test/resources/perf/task-sizes.sql" > "$TASK_RESULT/seed.txt" || return 1
  task_psql sairo -f "$HEAD_DIR/tools/perf/prepare-v128-list-index-fixture.sql" \
    -f "$HEAD_DIR/deploy/db-runtime/apply-v128.sql" > /dev/null || return 1
  task_psql sairo -f "$HEAD_DIR/src/test/resources/perf/launch-guard.sql" > /dev/null || return 1
  task_psql sairo -c 'VACUUM (ANALYZE)' || return 1
  task_psql postgres -c 'CREATE DATABASE sairo_trial_1 TEMPLATE sairo' || return 1
  task_psql postgres -c 'CREATE DATABASE sairo_trial_2 TEMPLATE sairo' || return 1
  task_run m migrate '-c%20statement_timeout=0' "$TASK_RESULT/migrate-m" || return 1
  task_psql sairo_trial_2 -c 'VACUUM (ANALYZE)' || return 1
  task_psql postgres -c 'CREATE DATABASE sairo_trial_3 TEMPLATE sairo_trial_2' || return 1
}

task_writer() {
  local database="$1" flag="$2" out="$3" t0
  while [[ ! -f "$flag" ]]; do
    t0="$(date +%s%3N)"
    psql -X -q -v ON_ERROR_STOP=1 -d "$database" -c "SET lock_timeout = '20s'" -c "UPDATE task SET updated_at = updated_at WHERE id = (SELECT id FROM task WHERE id >= (SELECT min(id) + floor(random() * (max(id) - min(id)))::bigint FROM task) ORDER BY id LIMIT 1)" > /dev/null 2>> "$out.error" \
      && echo "$(( $(date +%s%3N) - t0 ))" >> "$out"
    sleep 0.1
  done
}

upgrade_task_sizes() {
  local flag="$RUNNER_TEMP/task-upgraded" step started code=0 writer
  task_writer sairo_trial_3 "$flag" "$TASK_RESULT/upgrade-task-writes.txt" &
  writer=$!
  started="$(date +%s%3N)"
  task_run n migrate '-c%20statement_timeout=0%20-c%20sairo.defer_customer_phone_pair_backfill=on' "$TASK_RESULT/migrate-n" || code=1
  echo "migrate $(( $(date +%s%3N) - started ))ms (서버 시작 포함)" >> "$TASK_RESULT/upgrade.txt"
  for step in apply build backfill verify; do
    (( code == 0 )) || break
    started="$(date +%s%3N)"
    task_psql sairo_trial_3 -f "$HEAD_DIR/deploy/db-runtime/$step-v175.sql" > "$TASK_RESULT/$step-v175.txt" 2>&1 || code=1
    echo "$step $(( $(date +%s%3N) - started ))ms" >> "$TASK_RESULT/upgrade.txt"
  done
  touch "$flag"
  wait "$writer" || true
  sort -n "$TASK_RESULT/upgrade-task-writes.txt" | awk '{ v[NR] = $1 } END { printf "전환 중 업무 한 건 수정 %d회 중앙 %d 상위 1%% %d 최대 %dms (psql 접속 포함)\n", NR, v[int((NR + 1) / 2)], v[int(NR * 0.99)], v[NR] }' >> "$TASK_RESULT/upgrade.txt"
  task_psql sairo_trial_3 >> "$TASK_RESULT/upgrade.txt" <<'SQL'
SELECT view_kind, count(*) FROM task GROUP BY 1 ORDER BY 1;
SELECT relname, pg_size_pretty(pg_relation_size(oid)) FROM pg_class
WHERE relname IN ('task', 'task_view_count', 'task_view_delta', 'ix_task_office_view_due', 'ix_task_view_pending') ORDER BY 1;
SQL
  cat "$TASK_RESULT/upgrade.txt"
  return "$code"
}

measure_task_sizes() {
  local code=0 variant order="s m n" started
  [[ "$TRIAL_ORDER" == t,s ]] && order="n m s"
  upgrade_task_sizes || return 1
  echo "$order" > "$TASK_RESULT/order.txt"
  for variant in $order; do
    task_run "$variant" measure '-c%20statement_timeout=20000' "$TASK_RESULT/$variant" || code=1
  done
  for variant in m n; do
    task_run "$variant" writes '-c%20statement_timeout=20000' "$TASK_RESULT/$variant-writes" || code=1
  done
  task_psql postgres <<'SQL' || return 1
ALTER SYSTEM SET auto_explain.log_min_duration = 0;
ALTER SYSTEM SET auto_explain.log_analyze = on;
ALTER SYSTEM SET auto_explain.log_buffers = on;
ALTER SYSTEM SET auto_explain.log_timing = on;
SELECT pg_reload_conf();
SQL
  for variant in m n; do
    started="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    task_run "$variant" plans '-c%20statement_timeout=180000' "$TASK_RESULT/$variant-plans" || code=1
    docker logs --since "$started" pgcontainer > "$TASK_RESULT/$variant-plans/postgres.log" 2>&1
  done
  set_disk 0 0 "rbps=max wbps=max riops=max wiops=max"
  return "$code"
}
