#!/usr/bin/env bash
set -euo pipefail
own=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
source "$here/../v132-zero-payments/common.sh" "$1" "$2"
ask() { docker exec -i -e PGPASSWORD=isolated-migrator pg psql -X -qAt -F '|' -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_migrator -d "$db" -f - < "$own/running-work.sql" > "$out/answer.txt" 2> "$out/error.txt" || { cat "$out/error.txt"; return 1; }; }
stops() {
  local seen
  ask || { fail "$1: the query failed"; return; }
  sed 's/^/  /' "$out/answer.txt"
  expect "$1: last line" "$(tail -1 "$out/answer.txt" | cut -d'|' -f1)" "end reached"
  expect "$1: lines" "$(grep -c '^W' "$out/answer.txt")" 11
  seen=$(grep '^W' "$out/answer.txt" | awk -F'|' '{split($1, w, " "); for (i = 3; i <= 5; i++) if ($i ~ /멈춤$/) printf "%s%s:%s", (n++ ? " " : ""), w[1], i - 2}')
  expect "$1" "${seen:-none}" "$2"
}
change() { { echo "SET session_replication_role = replica;"; cat; } | admin "$db" > /dev/null; }
admin postgres -c "CREATE DATABASE clean OWNER boundary_migrator TEMPLATE base"
db=base
change <<'SQL'
DO $$ DECLARE c record; BEGIN
  FOR c IN SELECT conrelid::regclass AS t, conname FROM pg_constraint WHERE contype = 'c'
    AND conrelid IN ('public.import_batch'::regclass, 'public.export_job'::regclass, 'public.billing_charge_attempt'::regclass, 'public.refund_request'::regclass, 'public.system_job_run'::regclass)
  LOOP EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', c.t, c.conname); END LOOP; END $$;
ALTER ROLE sairo_member_runtime CONNECTION LIMIT 35;
ALTER ROLE sairo_operator_runtime CONNECTION LIMIT 25;
SQL
stops "as seeded" "W1:1 W1:2 W1:3 W6:2 W6:3 W7:3"
change <<< "UPDATE import_batch SET updated_at = now() - interval '61 minutes' WHERE status = 'EXECUTING'; UPDATE import_row_result SET updated_at = now() - interval '30 minutes' WHERE batch_id = 2;"
stops "a recent row keeps the import" "W1:1 W1:2 W1:3 W6:2 W6:3 W7:3"
change <<< "UPDATE import_row_result SET updated_at = now() - interval '61 minutes' WHERE batch_id = 2; UPDATE export_job SET status = 'FAILED' WHERE status = 'PENDING';"
stops "nothing open on 132" "W7:3"
change <<< "INSERT INTO shedlock (name, lock_until, locked_at, locked_by) VALUES ('probe', timezone('utc', now()) + interval '3 minutes', timezone('utc', now()), 'x')"
stops "a short job lock" "W7:3"
change <<< "UPDATE shedlock SET locked_at = timezone('utc', now()) - interval '5 minutes' WHERE name = 'probe'"
stops "a job lock kept five minutes" "W7:3"
change <<< "UPDATE shedlock SET locked_at = timezone('utc', now()) - interval '7 minutes' WHERE name = 'probe'"
stops "a job that runs for seven minutes" "W2:1 W2:2 W2:3 W7:3"
change <<< "UPDATE shedlock SET name = 'billing-cycle', locked_at = timezone('utc', now()) - interval '60 minutes', lock_until = timezone('utc', now()) - interval '30 minutes' WHERE name = 'probe'"
stops "a billing cycle past its limit" "W3:1 W3:2 W3:3 W7:3"
change <<< "UPDATE shedlock SET locked_at = timezone('utc', now()) - interval '60 minutes', lock_until = timezone('utc', now()) - interval '50 minutes' WHERE name = 'billing-cycle'"
stops "a billing cycle that ended" "W7:3"
change <<< "UPDATE billing_charge_attempt SET result = 'PROCESSING', attempted_at = now() - interval '4 minutes' WHERE id = (SELECT min(id) FROM billing_charge_attempt)"
stops "a payment being sent" "W4:1 W4:2 W4:3 W7:3"
change <<< "UPDATE billing_charge_attempt SET attempted_at = now() - interval '6 minutes' WHERE result = 'PROCESSING'; UPDATE refund_request SET status = 'PROCESSING', pg_requested_at = now() - interval '4 minutes'"
stops "a refund being sent" "W4:1 W4:2 W4:3 W7:3"
change <<< "UPDATE refund_request SET status = 'COMPLETED'; UPDATE billing_charge_attempt SET result = 'SUCCESS' WHERE result = 'PROCESSING'; INSERT INTO system_job_run (job_name, idempotency_key, status, started_at) VALUES ('import-support-payment', 'probe', 'RUNNING', now() - interval '69 minutes'), ('other', 'probe2', 'RUNNING', now())"
stops "a support payment job" "W5:1 W5:2 W5:3 W7:3"
change <<< "DELETE FROM system_job_run WHERE idempotency_key LIKE 'probe%'; ALTER ROLE sairo_member_runtime CONNECTION LIMIT 29"
stops "a low connection limit" "W7:3 W9:2 W9:3"
change <<< "ALTER ROLE sairo_member_runtime CONNECTION LIMIT 35"
{ echo "BEGIN; SELECT 1;"; sleep 40; echo "COMMIT;"; } | admin base > /dev/null &
held=$!
sleep 5
stops "a long transaction" "W7:3 W11:1 W11:2 W11:3"
wait "$held"
stops "the long transaction ended" "W7:3"
db=clean
change <<< "UPDATE import_batch SET updated_at = now() - interval '61 minutes' WHERE status = 'EXECUTING'; UPDATE import_row_result SET updated_at = now() - interval '61 minutes'; UPDATE export_job SET status = 'FAILED', failure_reason = 'x' WHERE status = 'PENDING'"
admin clean < "$runtime/revoke-public.sql"
admin clean -c "GRANT CONNECT ON DATABASE clean TO sairo_member_runtime, sairo_operator_runtime"
admin clean -c "COMMENT ON TABLE flyway_schema_history IS 'sairo-split-grants-through=132'"
stops "the copy on 132" "W7:3"
step up first 169 clean
stops "nothing open on 169" "W7:1"
change <<< "COMMENT ON TABLE flyway_schema_history IS 'sairo-split-grants-through=132'"
stops "grants behind the schema" "W7:1 W8:1 W8:2 W8:3"
echo "== result: ${#failures[@]} failed"
[ "${#failures[@]}" -eq 0 ]
