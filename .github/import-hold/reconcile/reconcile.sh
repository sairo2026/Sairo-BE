#!/usr/bin/env bash
set -euo pipefail
folder=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
source "$folder/common.sh" "$1" "$2"
read_items() { admin "$1" < "$folder/after-m-failures.sql" | sed 's/^end reached|.*/end reached/'; }
faults() {
  admin "$1" <<'SQL'
SET session_replication_role = replica;
DO $$
DECLARE c record;
BEGIN
  FOR c IN SELECT conrelid::regclass AS t, conname FROM pg_constraint WHERE contype = 'c' AND conrelid IN
    ('public.import_batch'::regclass, 'public.import_row_result'::regclass, 'public.export_job'::regclass, 'public.billing_invoice'::regclass, 'public.billing_charge_attempt'::regclass, 'public.system_job_run'::regclass)
  LOOP EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', c.t, c.conname); END LOOP;
END $$;
CREATE TEMP TABLE b AS SELECT * FROM public.import_batch ORDER BY id LIMIT 1;
UPDATE b SET created_at = '2026-12-20 00:00+09', updated_at = '2027-01-03 01:10+09';
UPDATE b SET id = 9001, status = 'COMPLETED', failed_count = 1, succeeded_count = 4, failure_reason = NULL; INSERT INTO public.import_batch SELECT * FROM b;
UPDATE b SET id = 9002, status = 'FAILED', failed_count = 2, succeeded_count = 0, failure_reason = 'x'; INSERT INTO public.import_batch SELECT * FROM b;
UPDATE b SET id = 9003, status = 'COMPLETED', failed_count = 0, succeeded_count = 5, failure_reason = NULL; INSERT INTO public.import_batch SELECT * FROM b;
UPDATE b SET id = 9004, status = 'COMPLETED', failed_count = 3, updated_at = '2027-01-02 23:59:59+09'; INSERT INTO public.import_batch SELECT * FROM b;
UPDATE b SET id = 9005, status = 'EXECUTING', failed_count = NULL, succeeded_count = NULL, updated_at = '2027-01-03 01:12+09'; INSERT INTO public.import_batch SELECT * FROM b;
INSERT INTO public.import_row_result (id, batch_id, office_id, source_row_number, result, failure_reason, created_at, updated_at)
SELECT v.id, v.batch, (SELECT office_id FROM b), v.n, v.result, v.reason, v.at::timestamptz, v.at::timestamptz FROM (VALUES
  (9101, 9001, 3, 'FAILED', 'SAVE_ERROR: a b', '2027-01-03 01:10+09'), (9102, 9001, 4, 'SUCCEEDED', NULL, '2027-01-03 01:10+09'),
  (9103, 9002, 1, 'FAILED', 'SAVE_ERROR: a b', '2027-01-03 01:11+09'), (9104, 9004, 1, 'FAILED', 'SAVE_ERROR: a b', '2027-01-02 23:59:59+09')) AS v(id, batch, n, result, reason, at);
CREATE TEMP TABLE e AS SELECT * FROM public.export_job ORDER BY id LIMIT 1;
UPDATE e SET id = 9201, scope = 'FULL', status = 'FAILED', updated_at = '2027-01-03 01:13+09'; INSERT INTO public.export_job SELECT * FROM e;
UPDATE e SET id = 9202, status = 'COMPLETED'; INSERT INTO public.export_job SELECT * FROM e;
INSERT INTO public.system_job_run (id, job_name, idempotency_key, status, started_at, finished_at, attempt_count, error_code) VALUES
  (9301, 'billing-renewal', 'k1', 'FAILED', '2027-01-03 01:05+09', '2027-01-03 01:06+09', 1, 'X'), (9302, 'billing-renewal', 'k2', 'RUNNING', '2026-12-30 01:05+09', NULL, 1, NULL),
  (9303, 'billing-renewal', 'k3', 'SUCCESS', '2027-01-03 01:05+09', '2027-01-03 01:06+09', 2, NULL), (9304, 'billing-renewal', 'k4', 'SUCCESS', '2027-01-03 01:05+09', '2027-01-03 01:06+09', 1, NULL),
  (9305, 'billing-renewal', 'k5', 'FAILED', '2027-01-02 01:05+09', '2027-01-02 01:06+09', 1, 'X');
CREATE TEMP TABLE i AS SELECT * FROM public.billing_invoice ORDER BY id LIMIT 1;
UPDATE i SET id = 9401, status = 'UNBILLED', created_at = '2027-01-03 01:07+09', billing_period_start = '2030-01-01'; INSERT INTO public.billing_invoice SELECT * FROM i;
UPDATE i SET id = 9402, status = 'PAID', billing_period_start = '2030-02-01'; INSERT INTO public.billing_invoice SELECT * FROM i;
UPDATE i SET id = 9403, status = 'PROCESSING', billing_period_start = '2030-03-01', created_at = '2026-12-01'; INSERT INTO public.billing_invoice SELECT * FROM i;
INSERT INTO public.billing_charge_attempt (id, invoice_id, attempt_no, attempted_at, result, pg_order_id, idempotency_key, resolved_at, failure_category, failure_reason) VALUES
  (9501, 9402, 1, '2027-01-03 01:07+09', 'SUCCESS', 'order-9501', '00000000-0000-4000-8000-000000009501', '2027-01-03 01:08+09', NULL, NULL),
  (9502, 9403, 1, '2026-12-01 01:07+09', 'PROCESSING', 'order-9502', '00000000-0000-4000-8000-000000009502', NULL, NULL, 'NOT_SENT_YET UNBILLED null null'),
  (9503, 9403, 2, '2027-01-02 01:07+09', 'FAILED', 'order-9503', '00000000-0000-4000-8000-000000009503', '2027-01-02 01:08+09', 'OTHER', 'x'),
  (9504, 9403, 3, '2027-01-03 01:07+09', 'FAILED', 'order-9504', '00000000-0000-4000-8000-000000009504', '2027-01-03 01:08+09', 'OTHER', 'NOT_SENT_BY_FINAL_CHECK'),
  (9505, 9403, 4, '2027-01-03 01:07+09', 'FAILED', 'order-9505', '00000000-0000-4000-8000-000000009505', '2027-01-03 01:08+09', 'OTHER', 'NOT_SENT_BY_FINAL_CHECK 김가나'),
  (9506, 9403, 5, '2027-01-03 01:07+09', 'FAILED', 'order-9506', '00000000-0000-4000-8000-000000009506', '2027-01-03 01:08+09', 'OTHER', 'CLOSED_BY_ORDER_INQUIRY');
SQL
}
cat > "$out/expected.txt" <<'X'
F1 import row|9101|batch 9001 row 3 COMPLETED SAVE_ERROR|01-03 01:10:00
F1 import row|9103|batch 9002 row 1 FAILED SAVE_ERROR|01-03 01:11:00
F2 import batch|9001|COMPLETED failed_count 1 failed rows 1|01-03 01:10:00
F2 import batch|9002|FAILED failed_count 2 failed rows 1 with reason|01-03 01:10:00
F2 import batch|9005|EXECUTING failed_count 0 failed rows 0|01-03 01:12:00
F3 export|9201|FULL FAILED|01-03 01:13:00
F4 job|9301|billing-renewal FAILED attempts 1 X|01-03 01:06:00
F4 job|9302|billing-renewal RUNNING attempts 1 -|12-30 01:05:00
F4 job|9303|billing-renewal SUCCESS attempts 2 -|01-03 01:06:00
F5 payment attempt|9501|invoice 9402 PAID attempt 1 SUCCESS - -|01-03 01:08:00
F5 payment attempt|9502|invoice 9403 PROCESSING attempt 1 PROCESSING - before-send|12-01 01:07:00
F5 payment attempt|9504|invoice 9403 PROCESSING attempt 3 FAILED OTHER not-sent|01-03 01:08:00
F5 payment attempt|9505|invoice 9403 PROCESSING attempt 4 FAILED OTHER answered|01-03 01:08:00
F5 payment attempt|9506|invoice 9403 PROCESSING attempt 5 FAILED OTHER closed|01-03 01:08:00
F6 invoice without attempt|9401|SUBSCRIPTION UNBILLED|01-03 01:07:00
X
prepare upgraded base
step upgraded first 169 upgraded
expect "upgraded state" "$(state upgraded)" "169 0 sairo-split-grants-through=169 0"
for db in base upgraded; do
  echo "== $db"
  read_items "$db" | tee "$out/$db-before.txt"
  admin "$db" < "$folder/before-m-writers.sql" > "$out/$db-writers.txt"
  cat "$out/$db-writers.txt"
  expect "$db forecast lines" "$(grep -cE '^(A[1-4]|B1|C1|R[1-3]) .*[|][0-9]+$' "$out/$db-writers.txt")" 9
  expect "$db forecast end" "$(tail -n 1 "$out/$db-writers.txt" | cut -d'|' -f1)" "end reached"
  faults "$db"
  read_items "$db" > "$out/$db-after.txt"
  diff "$out/$db-before.txt" "$out/$db-after.txt" | sed -n 's/^> //p' | grep -v '|total|' | sort > "$out/$db-added.txt" || true
  if diff "$out/expected.txt" "$out/$db-added.txt"; then pass "$db lists exactly the fifteen faults"; else fail "$db items differ"; fi
  for kind in F1 F2 F3 F4 F5 F6; do
    expect "$db $kind total" "$(grep "^$kind .*|total|" "$out/$db-after.txt" | cut -d'|' -f3)" "$(grep "^$kind " "$out/$db-after.txt" | grep -vc '|total|')"
  done
  admin "$db" < "$folder/before-m-writers.sql" > "$out/$db-writers-after.txt"
  expect "$db running import is seen" "$(grep '^C1 ' "$out/$db-writers-after.txt" | cut -d'|' -f2)" "$(($(grep '^C1 ' "$out/$db-writers.txt" | cut -d'|' -f2) + 1))"
  expect "$db running charge is seen" "$(grep '^A4 ' "$out/$db-writers-after.txt" | cut -d'|' -f2)" "$(($(grep '^A4 ' "$out/$db-writers.txt" | cut -d'|' -f2) + 1))"
  expect "$db end" "$(tail -n 1 "$out/$db-after.txt")" "end reached"
done
printf '%s\n' "${failures[@]+"${failures[@]}"}"
[ "${#failures[@]}" = 0 ]
