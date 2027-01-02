#!/usr/bin/env bash
set -euo pipefail
folder=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
provider_secret="test_sk_"synthetic
source "$folder/common.sh" "$1" "$2"
here=$folder

echo "== renewals charged by the production source and taken over by the first-step image"
mkdir -p "$WORK/provider" && chmod 777 "$WORK/provider"
touch "$WORK/provider/calls" && chmod 666 "$WORK/provider/calls"
docker run -d --name provider --network apps -v "$here/provider.py:/provider.py:ro" -v "$WORK/provider:/calls" \
  python:3.13-alpine python /provider.py /calls/calls >/dev/null
for _ in $(seq 30); do curl -fsS -m 2 "http://$(address provider):8080/ready" >/dev/null 2>&1 && break; sleep 1; done
calls() { grep -cE "$1" "$WORK/provider/calls" || true; }
prepare pay base
key=$(python3 - <<'PY'
import base64, hashlib, os
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
secret = hashlib.sha256(b"sairo-local-dev-billing-key-encryption-do-not-use-in-prod").digest()
iv = os.urandom(12)
print(base64.b64encode(iv + AESGCM(secret).encrypt(iv, b"synthetic-billing-key", None)).decode())
PY
)
credential=$(python3 -c 'import hashlib,sys; print(hashlib.sha256(("sairo:toss-credential:" + sys.argv[1]).encode()).hexdigest())' "$provider_secret")
admin pay -v billing_key="$key" -v credential="$credential" < "$here/payers.sql"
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
  [ -n "$now" ] || { fail "no billing cycle finished"; docker logs --tail 80 "$running"; exit 1; }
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
running=old-operator
start_app old-operator prod OPERATOR operator pay true
healthy old-operator || { fail "operator start"; exit 1; }
cycle
marks 201 212
expect "renewals before the upgrade" "$(marks 201 212 | grep -c 'ACTIVE invoices=1 PAID attempts=1 SUCCESS period=exact job=SUCCESS/1/-')" 12
step pay first 169 pay || fail "upgrade"
expect "state" "$(state pay)" "169 0 sairo-split-grants-through=169 0"
admin pay < "$here/faults.sql"
due 221 222 223 231
echo "due set at $(date -u +%T)"
cycle
marks 221
cached
expect "invoice insert refused" "$(marks 221 223 | grep -cE 'ACTIVE invoices=0 none attempts=0 none period=waiting job=FAILED/1/' || true)" 0
expect "approval left unsaved by the old server" "$(marks 231 231 | grep -cE 'ACTIVE invoices=1 PROCESSING attempts=1 PROCESSING period=waiting job=FAILED/1/')" 1
expect "charges received by the provider" "$(calls ' charge ')" 16
running=first-operator
start_app first-operator first OPERATOR operator pay true
healthy first-operator || { fail "first-step operator start"; exit 1; }
docker stop -t 150 old-operator >/dev/null
echo "old server stopped at $(date -u +%T), exit $(docker inspect -f '{{.State.ExitCode}}' old-operator)"
docker logs old-operator > "$out/old-operator.log" 2>&1
expect "approval still unsaved at the takeover" "$(marks 231 231 | grep -c 'PROCESSING attempts=1 PROCESSING')" 1
for _ in $(seq 7); do
  cycle
  marks 221
  single
  if marks 231 231 | grep -q ' PAID '; then break; fi
done
expect "refused renewal charged once by the first-step server" "$(marks 221 223 | grep -c 'ACTIVE invoices=1 PAID attempts=1 SUCCESS period=exact')" 3
expect "unsaved approval confirmed by the first-step server" "$(marks 231 231 | grep -c 'ACTIVE invoices=1 PAID attempts=1 SUCCESS period=exact')" 1
before=$(marks 221)
cycle
expect "nothing changes in the cycle after that" "$([ "$before" = "$(marks 221)" ] && echo same || echo different)" same
single
expect "charges received by the provider" "$(calls ' charge ')" 16
expect "customers charged" "$(awk '$2 == "charge" {print $4}' "$WORK/provider/calls" | sort -u | wc -l)" 16
expect "cancellations received by the provider" "$(calls ' cancel ')" 0
expect "refunds made for these offices" "$(admin pay -c "SELECT count(*) FROM refund_request WHERE office_id > 200")" 0
notices() { admin pay -c "SELECT count(*) FROM notification WHERE office_id = $1 AND notification_type = 'PAYMENT'"; }
expect "payment notices as many as for an ordinary renewal" "$(notices 231)" "$(notices 222)"
admin pay -c "SELECT 'reconciliation ' || status || ' ' || count(*) || ' unresolved ' || count(*) FILTER (WHERE resolved_at IS NULL) FROM billing_reconciliation_entry GROUP BY status"
cached
cp "$WORK/provider/calls" "$out/provider.calls"
grep -E "$(admin pay -c "SELECT a.pg_order_id FROM billing_charge_attempt a JOIN billing_invoice i ON i.id = a.invoice_id WHERE i.office_id = 231")" "$out/provider.calls" | sed -E 's/SAIRO-([0-9]+)-([0-9]+)-[^ ]*/order \1-\2/'
docker logs first-operator > "$out/first-operator.log" 2>&1
echo "== result: ${#failures[@]} failed"
printf 'CHECK_FAIL %s\n' ${failures[@]+"${failures[@]}"}
[ "${#failures[@]}" -eq 0 ]
