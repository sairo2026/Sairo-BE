#!/usr/bin/env bash
set -euo pipefail
folder=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
mode=$3
provider_secret="test_sk_"synthetic
source "$folder/common.sh" "$1" "$2"
here=$folder
mkdir -p "$WORK/provider" && chmod 777 "$WORK/provider"
touch "$WORK/provider/calls" && chmod 666 "$WORK/provider/calls"
docker run -d --name provider --network apps -v "$here/provider.py:/provider.py:ro" -v "$WORK/provider:/calls" \
  python:3.13-alpine python /provider.py /calls/calls >/dev/null
for _ in $(seq 30); do curl -fsS -m 2 "http://$(address provider):8080/ready" >/dev/null 2>&1 && break; sleep 1; done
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
admin pay <<'SQL'
DO $$
DECLARE item record;
BEGIN
  FOR item IN SELECT c.oid::regclass AS tab, pg_get_serial_sequence(c.oid::regclass::text, 'id') AS seq
    FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'id'
    WHERE c.relkind = 'r' AND c.relnamespace = 'public'::regnamespace
  LOOP
    IF item.seq IS NOT NULL THEN
      EXECUTE format('SELECT setval(%L, greatest((SELECT coalesce(max(id), 0) FROM %s), 1) + 1000)', item.seq, item.tab);
    END IF;
  END LOOP;
END $$;
SQL
paid() { admin pay -c "SELECT count(*) FROM billing_invoice WHERE subscription_id BETWEEN $1 AND $2 AND status = 'PAID'"; }
seen="-infinity"
cycle() {
  local now=""
  for _ in $(seq 160); do
    now=$(admin pay -c "SELECT locked_at FROM shedlock WHERE name = 'billing-cycle' AND locked_at > '$seen' AND lock_until < locked_at + interval '10 minutes'")
    [ -z "$now" ] || break
    sleep 4
  done
  [ -n "$now" ] || { fail "no billing cycle finished"; docker logs --tail 80 old-operator; exit 1; }
  seen=$now
  echo "-- billing cycle that began $seen"
}
due() {
  admin pay -c "SET session_replication_role = replica;
    UPDATE subscription s SET current_period_end = v.due, current_period_start = v.begun, cycle_anchor_at = v.begun
    FROM (SELECT d.due, ((d.due AT TIME ZONE 'Asia/Seoul') - interval '1 month') AT TIME ZONE 'Asia/Seoul' AS begun
          FROM (SELECT now() - interval '1 second' AS due) d) v WHERE s.id IN (221, 222, 223)" >/dev/null
}
pids() { admin pay < "$here/conn-pids.sql" > "$out/pids.txt"; [ "$(tail -n 1 "$out/pids.txt" | cut -d'|' -f1)" = "end reached" ] || { fail "connection list"; exit 1; }; sed -n 's/^conn|\([^|]*\)|\([0-9]*\)|.*/\2 \1/p' "$out/pids.txt" | sort; }
faults_after() {
  docker logs pg > "$out/pg.log" 2>&1
  python3 - "$out/pg.log" "$1" "$2" "$3" <<'PY'
import re, sys
from collections import Counter
from datetime import datetime, timezone
path, start, end, label = sys.argv[1:]
low, high = float(start), float(end)
lines = open(path, encoding="utf-8", errors="replace").read().split("\n")
found, other = Counter(), Counter()
for n, line in enumerate(lines):
    parts = line.split("|", 4)
    if len(parts) < 5 or parts[2] != "pay" or "ERROR:" not in parts[4]:
        continue
    at = datetime.strptime(parts[0].replace(" UTC", ""), "%Y-%m-%d %H:%M:%S.%f").replace(tzinfo=timezone.utc).timestamp()
    if not low <= at < high:
        continue
    text = parts[4].split("ERROR:", 1)[1].strip()
    statement = next((l for l in lines[n + 1:n + 6] if "STATEMENT:" in l and l.split("|")[1] == parts[1]), "")
    target = re.search(r"STATEMENT:\s*(insert into \w+|\w+)", statement, re.I)
    if "cached plan" in text:
        found[(parts[3], target.group(1).lower() if target else "?")] += 1
    else:
        other[(parts[3], text[:120])] += 1
for (user, what), count in sorted(found.items()):
    print(f"  cached plan {count} x {user} {what}", file=sys.stderr)
for (user, what), count in sorted(other.items()):
    print(f"  other {count} x {user} {what}", file=sys.stderr)
print(f"FAULT TABLES {label}: " + (", ".join(sorted({w.rsplit(" ", 1)[-1] for _, w in found})) or "-"), file=sys.stderr)
print(f"FAULTS {label}: cached plan {sum(found.values())}, other {sum(other.values())}", file=sys.stderr)
print(sum(found.values()), sum(other.values()))
PY
}
marks() { admin pay -c "SELECT (SELECT count(*) FROM import_row_result WHERE result = 'FAILED') || ' ' || (SELECT count(*) FROM import_batch WHERE status = 'FAILED') || ' ' || (SELECT count(*) FROM export_job WHERE status = 'FAILED')"; }
start_app old-member prod MEMBER member pay false 10 5
start_app old-operator prod OPERATOR operator pay true 5 1
healthy old-member old-operator || { fail "the earlier pair did not start"; exit 1; }
cycle
expect "renewals before the upgrade" "$(paid 201 212)" 12
python3 "$here/saves.py" "$(address old-member)" "$out/calls.jsonl" warm 14 1 12 0 4 "$out/kept.json"
before=$(marks)
echo "failed rows, batches, exports before the upgrade: $before"
warm=$(pids); echo "connections before the upgrade"; echo "$warm"
step pay first 169 pay || fail "upgrade"
expect "state" "$(state pay)" "169 0 sairo-split-grants-through=169 0"
finished=$(date +%s.%N)
earlier=$(pids); echo "connections when the database step ended"; echo "$earlier"
if [ "$mode" = wait ]; then
  last=""
  for _ in $(seq 170); do
    curl -fsS -m 5 "http://$(address old-member):8080/actuator/health" >/dev/null || fail "member health while waiting"
    left=$(comm -12 <(echo "$earlier") <(pids))
    if [ "$left" != "$last" ]; then echo "$(( $(date +%s) - ${finished%.*} ))s: $(grep -c . <<<"$left" || true) of the earlier connections left: $(tr '\n' ',' <<<"$left")"; last=$left; fi
    [ -n "$left" ] || break
    sleep 15
  done
  expect "earlier connections left" "$(comm -12 <(echo "$earlier") <(pids) | wc -l | tr -d ' ')" 0
  echo "all replaced after $(( $(date +%s) - ${finished%.*} ))s"
fi
began=$(date +%s.%N)
[ "$mode" = now ] || faults_after "$finished" "$began" "while waiting" >/dev/null
due
python3 "$here/saves.py" "$(address old-member)" "$out/calls.jsonl" after 6 2 4 10 10 "$out/kept.json"
cycle
cycle
sleep 2
read -r plans others < <(faults_after "$began" "$(date +%s.%N)" "after the saves began")
after=$(marks)
echo "failed rows, batches, exports: before $before, after $after"
wrong=$(python3 -c '
import json,sys
from collections import Counter
bad=Counter((k,s) for at,label,k,s,note in map(json.loads,open(sys.argv[1],encoding="utf-8")) if label=="after" and not 200<=s<400)
print(sum(bad.values())); print(dict(bad),file=sys.stderr)' "$out/calls.jsonl")
tables=$(admin pay -c "SELECT string_agg(t || ' ' || n, ', ' ORDER BY t) FROM (
  SELECT 'app_user' t, count(*) n FROM app_user WHERE created_at > to_timestamp($began) UNION ALL
  SELECT 'billing_invoice', count(*) FROM billing_invoice WHERE created_at > to_timestamp($began) UNION ALL
  SELECT 'customer_consultation', count(*) FROM customer_consultation WHERE created_at > to_timestamp($began) UNION ALL
  SELECT 'customer_consultation_revision', count(*) FROM customer_consultation_revision WHERE corrected_at > to_timestamp($began) UNION ALL
  SELECT 'customer_demand_condition', count(*) FROM customer_demand_condition WHERE created_at > to_timestamp($began) UNION ALL
  SELECT 'export_job', count(*) FROM export_job WHERE created_at > to_timestamp($began) UNION ALL
  SELECT 'import_batch', count(*) FROM import_batch WHERE created_at > to_timestamp($began) UNION ALL
  SELECT 'import_record_link', count(*) FROM import_record_link WHERE created_at > to_timestamp($began) UNION ALL
  SELECT 'property', count(*) FROM property WHERE created_at > to_timestamp($began)) v")
echo "rows saved after: $tables"
if [ "$mode" = wait ]; then
  expect "cached plan errors after every connection was replaced" "$plans" 0
  expect "failed requests after every connection was replaced" "$wrong" 0
  expect "failed import rows, batches and exports" "$after" "$before"
  expect "renewals charged in the next cycle" "$(paid 221 223)" 3
  expect "tables without a new row" "$(tr ',' '\n' <<<"$tables" | grep -c ' 0$' || true)" 0
else
  if [ "$plans" -gt 0 ]; then pass "without waiting there are $plans cached plan errors, $wrong failed requests, $(paid 221 223) of 3 renewals charged"; else fail "without waiting no cached plan error appeared, the comparison proves nothing"; fi
fi
docker logs old-member > "$out/old-member.log" 2>&1
docker logs old-operator > "$out/old-operator.log" 2>&1
echo "member pool warnings $(grep -c 'SQLSTATE(0A000)' "$out/old-member.log" || true), operator $(grep -c 'SQLSTATE(0A000)' "$out/old-operator.log" || true)"
echo "== result: ${#failures[@]} failed"
printf 'CHECK_FAIL %s\n' ${failures[@]+"${failures[@]}"}
[ "${#failures[@]}" -eq 0 ]
