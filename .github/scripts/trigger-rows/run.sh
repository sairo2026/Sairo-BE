#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
out="$root/publish"
mkdir -p "$out"
export PGHOST=127.0.0.1 PGUSER=postgres PGPASSWORD=postgres
bench() {
  docker run --rm --network host --user "$(id -u)" -v "$RUNNER_TEMP:/work" -w /work \
    -e PGHOST -e PGUSER -e PGPASSWORD postgres:17-alpine pgbench "$@"
}
lscpu | grep 'Model name' | tee "$out/cpu.txt"

psql -X -q -v ON_ERROR_STOP=1 -d seed -f "$here/seed.sql"
psql -X -q -v ON_ERROR_STOP=1 -d seed -f "$here/work.sql"
for variant in off plain capture; do
  psql -X -q -v ON_ERROR_STOP=1 -d postgres -c "CREATE DATABASE $variant TEMPLATE seed"
done
psql -X -q -v ON_ERROR_STOP=1 -d plain -f "$here/without-capture.sql"
for variant in plain capture; do
  [[ "$(psql -X -At -d "$variant" -f "$root/deploy/db-runtime/start-task-view.sql" | tail -1)" == READY ]]
done

echo 'round,variant,kind,rows,ms,subxacts,overflowed' > "$out/writes.csv"
for round in 1 2 3 4 5; do
  order=(off plain capture)
  (( round % 2 )) || order=(capture plain off)
  for variant in "${order[@]}"; do
    for kind in insert assign share insert-once handover-once; do
      for rows in 1 10 64 65 200 1000; do
        psql -X -q -At -v ON_ERROR_STOP=1 -d "$variant" > "$RUNNER_TEMP/one.txt" <<SQL
CHECKPOINT;
BEGIN;
CALL bench_rows('$kind', 1, 2);
ROLLBACK;
BEGIN;
SELECT clock_timestamp() AS began \gset
CALL bench_rows('$kind', $rows, 1);
SELECT '$round,$variant,$kind,$rows,' || round(extract(epoch FROM clock_timestamp() - :'began'::timestamptz)::numeric * 1000, 2)
    || ',' || s.subxact_count || ',' || s.subxact_overflowed
FROM pg_stat_get_backend_idset() AS b(id)
CROSS JOIN LATERAL pg_stat_get_backend_subxact(b.id) s
WHERE pg_stat_get_backend_pid(b.id) = pg_backend_pid();
ROLLBACK;
SQL
        cat "$RUNNER_TEMP/one.txt" >> "$out/writes.csv"
      done
    done
  done
done

cat > "$RUNNER_TEMP/read.sql" <<'SQL'
\set office random(1, 20)
SELECT t.id, t.title FROM task t JOIN bench_office b ON b.office_id = t.office_id
WHERE b.n = :office AND t.status = 'TODO' ORDER BY t.due_date, t.due_time, t.id LIMIT 50;
SQL
cat > "$RUNNER_TEMP/write.sql" <<'SQL'
\set office random(1, 20)
BEGIN;
CALL bench_rows('assign', 200, :office);
SELECT pg_sleep(0.05);
ROLLBACK;
SQL
echo 'round,variant,writers,read_tps,read_avg_ms,read_p95_ms,read_p99_ms,write_tps,subtrans_hit,subtrans_read,lwlock_subtrans_samples,lwlock_samples,active_samples' > "$out/contention.csv"
for round in 1 2 3; do
  order=(off plain capture)
  (( round % 2 )) || order=(capture plain off)
  for variant in "${order[@]}"; do
    for writers in 1 4; do
      psql -X -q -d "$variant" -c 'VACUUM (ANALYZE) task, work_assignment_event' -c 'CHECKPOINT' \
        -c "SELECT pg_stat_reset_slru('subtransaction')" > /dev/null
      rm -f "$RUNNER_TEMP"/readlog*
      bench -n -d "$variant" -c "$writers" -j 1 -T 23 -f write.sql > "$RUNNER_TEMP/write.txt" 2>&1 &
      writing=$!
      sleep 2
      echo "SELECT count(*) FILTER (WHERE wait_event LIKE 'Subtrans%'), count(*) FILTER (WHERE wait_event_type = 'LWLock'), count(*) FROM pg_stat_activity WHERE state = 'active' AND pid <> pg_backend_pid() \\watch interval=0.05 count=380" | psql -X -q -At -d "$variant" > "$RUNNER_TEMP/waits.txt" &
      watching=$!
      bench -n -M prepared -d "$variant" -c 16 -j 2 -T 20 -l --log-prefix=readlog -f read.sql > "$RUNNER_TEMP/read.txt" 2>&1
      wait "$writing" "$watching"
      tail="$(cat "$RUNNER_TEMP"/readlog* | awk '{print $3}' | sort -n | awk '{v[NR]=$1} END {printf "%.2f,%.2f", v[int(NR*0.95)]/1000, v[int(NR*0.99)]/1000}')"
      echo "$round,$variant,$writers,$(awk '/^tps/ {print $3}' "$RUNNER_TEMP/read.txt"),$(awk '/^latency average/ {print $4}' "$RUNNER_TEMP/read.txt"),$tail,$(awk '/^tps/ {print $3}' "$RUNNER_TEMP/write.txt"),$(psql -X -At -F, -d "$variant" -c "SELECT blks_hit, blks_read FROM pg_stat_slru WHERE name = 'subtransaction'"),$(awk -F'|' 'NF==3 {a+=$1; b+=$2; c+=$3} END {print a+0 "," b+0 "," c+0}' "$RUNNER_TEMP/waits.txt")" >> "$out/contention.csv"
    done
  done
done

for variant in plain capture; do
  echo "$variant $(psql -X -At -d "$variant" -c 'SELECT count(*) FROM task_view_fault')" >> "$out/faults.txt"
done
psql -X -q -d postgres <<SQL | tee -a "$GITHUB_STEP_SUMMARY"
CREATE TABLE w (round int, variant text, kind text, rows int, ms numeric, subxacts int, overflowed boolean);
\copy w FROM '$out/writes.csv' CSV HEADER
SELECT kind, rows,
    percentile_cont(0.5) WITHIN GROUP (ORDER BY ms) FILTER (WHERE variant = 'off') AS off_ms,
    percentile_cont(0.5) WITHIN GROUP (ORDER BY ms) FILTER (WHERE variant = 'plain') AS plain_ms,
    percentile_cont(0.5) WITHIN GROUP (ORDER BY ms) FILTER (WHERE variant = 'capture') AS capture_ms,
    max(subxacts) FILTER (WHERE variant = 'capture') AS capture_subxacts,
    bool_or(overflowed) FILTER (WHERE variant = 'capture') AS capture_overflowed
FROM w GROUP BY kind, rows ORDER BY kind, rows;
SQL
cat "$out/cpu.txt" "$out/contention.csv" "$out/faults.txt" | tee -a "$GITHUB_STEP_SUMMARY"
