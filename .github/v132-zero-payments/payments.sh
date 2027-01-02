#!/usr/bin/env bash
set -euo pipefail
folder=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
source "$folder/common.sh" "$1" "$2"
here=$folder

echo "== counts of the query to run before the first step"
prepare writers base
change() { admin writers -c "SET session_replication_role = replica; $1" >/dev/null; }
counts() {
  admin writers < "$here/before-m-writers.sql" > "$out/writers.txt"
  grep -q '^end reached|' "$out/writers.txt" || fail "query did not reach its end"
  sed -nE 's/^([ABCR][0-9]) [^|]*\|([0-9]+)$/\1=\2/p' "$out/writers.txt" | paste -sd' ' -
}
change "DELETE FROM export_job WHERE status = 'PENDING'; DELETE FROM import_batch WHERE status IN ('UPLOADED','MAPPING','PREVIEW','EXECUTING')"
expect "nothing due" "$(counts)" "A1=0 A2=0 A3=0 A4=0 B1=0 C1=0 R1=0 R2=0 R3=0"
change "UPDATE subscription SET first_billing_scheduled_at = now() + interval '30 minutes' WHERE id = 4"
expect "first charge due" "$(counts)" "A1=1 A2=0 A3=0 A4=0 B1=0 C1=0 R1=0 R2=0 R3=0"
change "UPDATE subscription SET current_period_end = now() + interval '30 minutes' WHERE id = 1; UPDATE subscription SET current_period_end = now() + interval '90 minutes' WHERE id = 2"
expect "renewal due, another later than one hour" "$(counts)" "A1=1 A2=1 A3=0 A4=0 B1=0 C1=0 R1=0 R2=0 R3=0"
change "UPDATE billing_invoice SET next_retry_at = now() + interval '10 minutes' WHERE id = 70"
expect "retry due" "$(counts)" "A1=1 A2=1 A3=1 A4=0 B1=0 C1=0 R1=0 R2=0 R3=0"
change "INSERT INTO system_job_run (job_name, idempotency_key, status) VALUES ('billing-renewal', 'writers-running', 'RUNNING')"
expect "charge running" "$(counts)" "A1=1 A2=1 A3=1 A4=1 B1=0 C1=0 R1=0 R2=0 R3=0"
change "INSERT INTO export_job (office_id, created_by_membership_id, scope, status, created_at, file_expires_at) VALUES (1, 1, 'FULL', 'PENDING', now(), now() + interval '24 hours')"
expect "export waiting" "$(counts)" "A1=1 A2=1 A3=1 A4=1 B1=1 C1=0 R1=0 R2=0 R3=0"
change "INSERT INTO import_batch (office_id, uploaded_by_membership_id, source_system, target_type, file_object_key, file_name, status) VALUES (1, 1, 'fixture', 'CUSTOMER', 'fixture-a', 'a.xlsx', 'EXECUTING'), (1, 1, 'fixture', 'CUSTOMER', 'fixture-b', 'b.xlsx', 'PREVIEW')"
expect "import running, another waiting for its user" "$(counts)" "A1=1 A2=1 A3=1 A4=1 B1=1 C1=1 R1=0 R2=0 R3=1"
change "INSERT INTO subscription (office_id, plan, status, current_period_start, current_period_end, cycle_anchor_at) VALUES (9, 'SOLO', 'ACTIVE', now() - interval '1 month', now(), now() - interval '1 month'); INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason) VALUES (6, 'CLASSIFY', 901, 'fixture'); UPDATE subscription SET current_period_end = now() WHERE id = 6"
expect "internal test offices apart" "$(counts)" "A1=1 A2=1 A3=1 A4=1 B1=1 C1=1 R1=2 R2=0 R3=1"
change "INSERT INTO system_job_run (job_name, idempotency_key, status) SELECT 'billing-renewal', 'renewal:1:' || floor(extract(epoch FROM current_period_end))::bigint, 'SUCCESS' FROM subscription WHERE id = 1"
expect "renewal already finished" "$(counts)" "A1=1 A2=0 A3=1 A4=1 B1=1 C1=1 R1=2 R2=1 R3=1"
cat "$out/writers.txt"

echo "== renewals with the built-in synthetic gateway"
prepare pay base
key=$(python3 - <<'PY'
import base64, hashlib, os
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
secret = hashlib.sha256(b"sairo-local-dev-billing-key-encryption-do-not-use-in-prod").digest()
iv = os.urandom(12)
print(base64.b64encode(iv + AESGCM(secret).encrypt(iv, b"synthetic-billing-key", None)).decode())
PY
)
admin pay -v billing_key="$key" < "$here/payers.sql"
marks() {
  admin pay -c "SELECT s.id || ' ' || s.status || ' invoices=' || (SELECT count(*) FROM billing_invoice WHERE subscription_id = s.id)
      || ' ' || coalesce(i.status, 'none')
      || ' attempts=' || (SELECT count(*) FROM billing_charge_attempt a JOIN billing_invoice v ON v.id = a.invoice_id WHERE v.subscription_id = s.id)
      || ' ' || coalesce((SELECT max(a.result) FROM billing_charge_attempt a WHERE a.invoice_id = i.id), 'none')
      || ' period=' || CASE
           WHEN s.current_period_start = i.billing_period_start AND s.current_period_end = i.billing_period_end
            AND i.billing_period_start = j.scheduled_at AND i.billing_period_end = n.boundary THEN 'exact'
           WHEN s.current_period_end = j.scheduled_at THEN 'waiting' ELSE 'wrong' END
      || ' job=' || coalesce(j.status || '/' || j.attempt_count || '/' || coalesce(j.error_code, '-'), 'none')
      || ' | anchor ' || (s.cycle_anchor_at AT TIME ZONE 'Asia/Seoul')
      || ' | subscription ' || (s.current_period_start AT TIME ZONE 'Asia/Seoul') || ' ~ ' || (s.current_period_end AT TIME ZONE 'Asia/Seoul')
      || ' | invoice ' || coalesce((i.billing_period_start AT TIME ZONE 'Asia/Seoul') || ' ~ ' || (i.billing_period_end AT TIME ZONE 'Asia/Seoul'), 'none')
      || ' | due ' || coalesce((j.scheduled_at AT TIME ZONE 'Asia/Seoul')::text, 'none')
      || ' | boundary ' || coalesce((n.boundary AT TIME ZONE 'Asia/Seoul')::text, 'none')
      FROM subscription s
      LEFT JOIN LATERAL (SELECT * FROM billing_invoice WHERE subscription_id = s.id ORDER BY id DESC LIMIT 1) i ON true
      LEFT JOIN LATERAL (SELECT * FROM system_job_run WHERE job_name = 'billing-renewal' AND office_id = s.office_id ORDER BY id DESC LIMIT 1) j ON true
      LEFT JOIN LATERAL (SELECT min(b) AS boundary FROM (
          SELECT ((s.cycle_anchor_at AT TIME ZONE 'Asia/Seoul') + make_interval(months => m)) AT TIME ZONE 'Asia/Seoul' AS b
          FROM generate_series(1, 36) m) v WHERE b > j.scheduled_at) n ON true
      WHERE s.id BETWEEN ${1:-201} AND ${2:-299} ORDER BY s.id"
}
seen="-infinity"
cycle() {
  local now=""
  for _ in $(seq 130); do
    now=$(admin pay -c "SELECT locked_at FROM shedlock WHERE name = 'billing-cycle' AND locked_at > '$seen' AND lock_until < locked_at + interval '10 minutes'")
    [ -z "$now" ] || break
    sleep 4
  done
  [ -n "$now" ] || { fail "no billing cycle finished"; docker logs --tail 80 pay-operator; exit 1; }
  seen=$now
  echo "-- billing cycle that began $seen"
}
due() {
  local id
  for id in "$@"; do
    admin pay -c "SET session_replication_role = replica;
      UPDATE subscription s SET current_period_end = v.due, current_period_start = v.begun, cycle_anchor_at = v.begun
      FROM (SELECT d.due, ((d.due AT TIME ZONE 'Asia/Seoul') - interval '1 month') AT TIME ZONE 'Asia/Seoul' AS begun
            FROM (SELECT now() - interval '1 second' AS due) d) v WHERE s.id = $id" >/dev/null
  done
}
single() {
  expect "most charge attempts of one invoice" "$(admin pay -c "SELECT max(n) FROM (SELECT count(*) AS n FROM billing_charge_attempt a JOIN billing_invoice i ON i.id = a.invoice_id WHERE i.subscription_id > 200 GROUP BY a.invoice_id) v")" 1
  expect "subscriptions with two invoices" "$(admin pay -c "SELECT count(*) FROM (SELECT 1 FROM billing_invoice WHERE subscription_id > 200 GROUP BY subscription_id HAVING count(*) > 1) v")" 0
}
cached() {
  docker logs pg > "$out/pg.log" 2>&1
  python3 - "$out/pg.log" <<'PY'
import re, sys
from collections import Counter
lines = open(sys.argv[1], encoding="utf-8", errors="replace").read().split("\n")
found, other = Counter(), Counter()
for n, line in enumerate(lines):
    parts = line.split("|", 4)
    if len(parts) < 5 or parts[2] != "pay" or "ERROR:" not in parts[4]:
        continue
    text = parts[4].split("ERROR:", 1)[1].strip()
    statement = next((l for l in lines[n + 1:n + 6] if "STATEMENT:" in l and l.split("|")[1] == parts[1]), "")
    target = re.search(r"STATEMENT:\s*(\w+(?: into| from)? \w+)", statement)
    if "cached plan" in text:
        found[(parts[1], target.group(1) if target else "?")] += 1
    else:
        other[text] += 1
print("cached plan", dict(found), "other", dict(other))
PY
}
start_app pay-operator prod OPERATOR operator pay true
healthy pay-operator || { fail "operator start"; exit 1; }
cycle
marks 201 212
expect "renewals before the upgrade" "$(marks 201 212 | grep -c 'ACTIVE invoices=1 PAID attempts=1 SUCCESS period=exact job=SUCCESS/1/-')" 12
python3 "$here/columns.py" save pay "$out/base.json" "$out/pay-before.json"
step pay first 169 pay || fail "upgrade"
python3 "$here/columns.py" compare pay "$out/pay-before.json" billing_ subscription refund_ || fail "money columns changed by migrations"
expect "state" "$(state pay)" "169 0 sairo-split-grants-through=169 0"
admin pay < "$here/faults.sql"
due 221 222 223 231
echo "due set at $(date -u +%T)"
cycle
marks 221
cached
expect "invoice insert refused" "$(marks 221 223 | grep -cE 'ACTIVE invoices=0 none attempts=0 none period=waiting job=FAILED/1/' || true)" 0
expect "approvals saved after the upgrade" "$(marks 221 223 | grep -c 'ACTIVE invoices=1 PAID attempts=1 SUCCESS period=exact job=SUCCESS/1/-')" 3
expect "approval whose save failed" "$(marks 231 231 | grep -cE 'ACTIVE invoices=1 PROCESSING attempts=1 PROCESSING period=waiting job=FAILED/1/')" 1
single
cycle
marks 221
expect "refused renewal charged once in the next cycle" "$(marks 221 223 | grep -c 'ACTIVE invoices=1 PAID attempts=1 SUCCESS period=exact')" 3
expect "unconfirmed approval is not charged again" "$(marks 231 231 | grep -c 'invoices=1 PROCESSING attempts=1 PROCESSING')" 1
single
for _ in $(seq 7); do
  cycle
  marks 231 231
  echo "forced failures: $(admin pay -c "SELECT 'approval ' || (SELECT last_value || '/' || is_called FROM fault.applied) || ', recovery ' || (SELECT last_value || '/' || is_called FROM fault.recovered) || ', confirmation ' || (SELECT last_value || '/' || is_called FROM fault.confirmed)")"
  single
  if marks 231 231 | grep -q ' PAID '; then break; fi
done
expect "unconfirmed approval saved" "$(marks 231 231 | grep -c 'ACTIVE invoices=1 PAID attempts=1 SUCCESS period=exact')" 1
expect "each forced failure happened once" "$(admin pay -c "SELECT (SELECT last_value FROM fault.applied) || ' ' || (SELECT last_value FROM fault.recovered) || ' ' || (SELECT last_value FROM fault.confirmed)")" "1 2 2"
expect "refunds made for these offices" "$(admin pay -c "SELECT count(*) FROM refund_request WHERE office_id > 200")" 0
expect "all attempts" "$(admin pay -c "SELECT count(*) || ' ' || count(DISTINCT pg_order_id) || ' ' || count(DISTINCT pg_transaction_id) FROM billing_charge_attempt a JOIN billing_invoice i ON i.id = a.invoice_id WHERE i.office_id > 200")" "16 16 16"
cached
docker logs pay-operator > "$out/pay-operator.log" 2>&1
echo "== result: ${#failures[@]} failed"
printf 'CHECK_FAIL %s\n' ${failures[@]+"${failures[@]}"}
[ "${#failures[@]}" -eq 0 ]
