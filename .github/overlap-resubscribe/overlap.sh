#!/usr/bin/env bash
set -euo pipefail
mode=$3
source "$(dirname -- "${BASH_SOURCE[0]}")/setup.sh" "$1" "$2"
day=86400 charges=0 pause_at=0 resume_at=0 since=0
overlap() { python3 "$here/overlap.py" "$@"; }
host() { address "$1-member"; }
owner() { docker inspect -f '{{.Config.Hostname}}' "$1-operator"; }
clock() {
  local target=$1 seen
  move_clock "$((target - $(date +%s)))"
  seen=$(admin live -c "SELECT floor(extract(epoch FROM clock_timestamp()))::bigint")
  [ $((seen - target)) -ge 0 ] && [ $((seen - target)) -lt 30 ] || { echo "the clock did not move: $seen"; exit 1; }
  echo "  clock $(admin live -c "SELECT to_char(clock_timestamp() AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS')")"
}
changed() {
  local name who="CASE host(source)"
  for name in first-member:older-member next-member:newer-member first-operator:older-jobs next-operator:newer-jobs; do
    who+=" WHEN '$(address "${name%%:*}" 2>/dev/null || echo none)' THEN '${name##*:}'"
  done
  admin live -c "SELECT 'CHANGED ' || office_id || ' by ' || coalesce($who ELSE host(source) END, 'unknown') || ' at ' || to_char(at AT TIME ZONE 'Asia/Seoul', 'MM-DD HH24:MI:SS') || ': ' || change FROM audit.billing_change WHERE office_id IN (206, 210, 211) AND id > ${1:-0} ORDER BY id"
}
contract_choice() {
  admin live -c "SELECT 'OLDER_CHOICE ' || office_id || ' reads round ' || contract_round || ' ' || kind || ' of ' || (SELECT count(*) FROM billing_flat_rate_contract x WHERE x.office_id = c.office_id) || ' contracts' FROM (SELECT DISTINCT ON (office_id) * FROM billing_flat_rate_contract WHERE office_id IN (206, 210, 211) AND NOT billing_launch_paid_promotion_withdrawn(id) AND NOT billing_launch_paid_promotion_refund_closed(id) ORDER BY office_id, (kind = 'LAUNCH_TRIAL_CONTINUATION') DESC, id) c ORDER BY office_id"
}
cycles() { admin live -c "SELECT count(*) FROM audit.lock_event WHERE id > $since AND name = 'billing-cycle' AND kind = '$2' AND owner = '$(owner "$1")'"; }
all_cycles() { admin live -c "SELECT count(*) FROM audit.lock_event WHERE id > $since AND name = 'billing-cycle' AND kind = 'start'"; }
until_cycle() {
  for _ in $(seq 90); do
    [ "$(cycles "$1" "$2")" -ge 1 ] && return 0
    sleep 0.5
  done
  fail "$round_name: the billing cycle of $1 did not $2"
  return 1
}
rest_until() { while [ "$SECONDS" -lt "$1" ]; do sleep 1; done; }
plan_next() { pause_at=$(($1 + 270)) resume_at=$((SECONDS + 318)); }
repeated() { admin live < "$here/duplicates.sql"; }
checks() {
  local found
  expect "$1: charge calls" "$(sent)" "$charges"
  expect "$1: orders sent twice" "$(awk '$2 == "charge" {print $3}' "$WORK/provider/calls" | sort | uniq -d | wc -l)" 0
  found=$(repeated)
  if [ -z "$found" ]; then pass "$1: nothing is repeated"; else fail "$1: repeated"; echo "$found"; fi
  rows live | sed 's/^/  /'
}
round() {
  round_name=$1
  local target=$2 order=$3 began first second
  rest_until "$pause_at"
  docker pause first-operator next-operator > /dev/null
  rest_until "$resume_at"
  echo "== $round_name ($order)"
  clock "$target"
  since=$(admin live -c "SELECT coalesce(max(id), 0) FROM audit.lock_event")
  began=$SECONDS
  if [ "$order" = together ]; then
    docker unpause first-operator > /dev/null &
    docker unpause next-operator > /dev/null &
    wait
    if [ "$mode" = locked ]; then
      for _ in $(seq 90); do [ "$(admin live -c "SELECT count(*) FROM audit.lock_event WHERE id > $since AND name = 'billing-cycle' AND kind = 'end'")" -ge 1 ] && break; sleep 0.5; done
      sleep 10
      expect "$round_name: billing cycles that held the lock" "$(all_cycles)" 1
    else
      until_cycle first start || return 0
      until_cycle next start || return 0
      sleep 40
      expect "$round_name: billing cycles started within two seconds of each other" "$(admin live -c "SELECT count(*) = 2 AND max(at) - min(at) < interval '2 seconds' FROM audit.lock_event WHERE id > $since AND name = 'billing-cycle' AND kind = 'start'")" t
    fi
  else
    first=${order%%:*} second=${order##*:}
    docker unpause "$first-operator" > /dev/null
    until_cycle "$first" start && until_cycle "$first" end || { docker unpause "$second-operator" > /dev/null; return 0; }
    clock "$((target + 120))"
    docker unpause "$second-operator" > /dev/null
    until_cycle "$second" start && until_cycle "$second" end || return 0
    expect "$round_name: both servers finished a billing cycle" "$(all_cycles)" 2
  fi
  plan_next "$began"
  admin live -c "SELECT '  ' || name || ' ' || string_agg(CASE owner WHEN '$(owner first)' THEN 'first' WHEN '$(owner next)' THEN 'next' ELSE owner END, ',' ORDER BY id) FROM audit.lock_event WHERE id > $since AND kind = 'start' GROUP BY name ORDER BY name"
  checks "$round_name"
}

admin postgres -c "CREATE ROLE boundary_migrator LOGIN NOINHERIT PASSWORD '$MIGRATOR_WORD'"
admin postgres -c "CREATE DATABASE live OWNER boundary_migrator"
admin live -c "CREATE EXTENSION pgcrypto"
admin live < "$runtime/revoke-public.sql"
docker exec -i -e PGPASSWORD="$ADMIN_WORD" \
  -e SAIRO_MEMBER_VERIFIER="$(SAIRO_SCRAM_PASSWORD=$MEMBER_WORD python3 "$runtime/scram_verifier.py")" \
  -e SAIRO_OPERATOR_VERIFIER="$(SAIRO_SCRAM_PASSWORD=$OPERATOR_WORD python3 "$runtime/scram_verifier.py")" \
  pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d live < "$runtime/create-runtime-roles.sql"
step fresh prod 132 live fresh
admin live -v word="$PERSON_WORD" < "$here/seed.sql"
start prod MEMBER
healthy prod-member
offices sign "$(address prod-member)" first-owner:PRO:pay second-owner:PRO:pay
charges=2
expect "charges after the older contracts" "$(sent)" "$charges"
docker stop -t 60 prod-member > /dev/null
step upgrade first 169 live || fail "upgrade"
expect "schema of the older server" "$(state live)" "169 0 sairo-split-grants-through=169 0"
start first MEMBER
healthy first-member
step later next 173 live || fail "upgrade while the older server runs"
expect "schema of the newer server" "$(state live)" "173 0 sairo-split-grants-through=173 0"
admin live < "$here/audit.sql"
if [ "$mode" = unlocked ]; then
  admin live -c "CREATE TRIGGER audit_release_lock BEFORE INSERT OR UPDATE ON public.shedlock FOR EACH ROW EXECUTE FUNCTION audit.release_lock()"
fi

start next MEMBER
healthy next-member
admin live < "$here/january.sql"
overlap sign "$(host first)" "$(host next)" | tee "$out/sign.txt"
charges=8
grep -q '^SHARED_SESSION 200$' "$out/sign.txt" && pass "one login works on both servers" || fail "one login works on both servers"
expect "charge calls after both servers took the same requests at once" "$(sent)" "$charges"
expect "contracts of both versions" "$(admin live -c "SELECT string_agg(office_id || ':' || free_months || ':' || first_payment_amount_won, ' ' ORDER BY office_id) FROM billing_launch_paid_promotion_benefit")" \
  "201:3:29500 202:3:29500 206:1:19500 207:1:29500 208:1:39500 209:1:29500 210:1:19500 211:1:19500"
admin live < "$here/leases.sql"

round_name=boot
since=$(admin live -c "SELECT coalesce(max(id), 0) FROM audit.lock_event")
start first OPERATOR
start next OPERATOR
healthy first-operator
began=$SECONDS
healthy next-operator
sleep 30
expect "boot: a billing cycle ran" "$(admin live -c "SELECT $(all_cycles) >= 1")" t
plan_next "$began"
checks boot

free_end=$(admin live -c "SELECT floor(extract(epoch FROM max(free_period_ends_at)))::bigint FROM billing_launch_paid_promotion_benefit WHERE office_id BETWEEN 206 AND 209")
if [ "$mode" = locked ]; then from_first=first:next from_next=next:first; else from_first=together from_next=together; fi
round "thirty days left" "$((free_end - 30 * day + 120))" together
round "fourteen days left" "$((free_end - 14 * day + 120))" "$from_first"
round "seven days left" "$((free_end - 7 * day + 120))" together
overlap renewals "$(host first)" "$(host next)"
round "one day left" "$((free_end - day + 120))" "$from_next"
charges=$((charges + 3))
round "the free month is over" "$((free_end + 120))" together
LEAVERS="206 210 211"
for office in $LEAVERS; do
  expect "$office ended without a charge" "$(admin live -c "SELECT s.status || ' ' || (SELECT count(*) FROM billing_invoice i WHERE i.office_id = s.office_id) FROM subscription s WHERE s.office_id = $office")" "ENDED 1"
done
others() { admin live -c "SELECT md5(string_agg(s::text, '|' ORDER BY s.id)) FROM subscription s WHERE office_id NOT IN (206, 210, 211)"; }
before=$(others)
python3 "$here/resubscribe.py" come-back "$(host first)" "$(host next)" | tee "$out/come-back.txt"
charges=$((charges + 3))
expect "charge calls after three offices came back" "$(sent)" "$charges"
expect "the other offices did not change" "$(others)" "$before"
expect "server errors shown to the offices that came back" "$(sed -n 's/^SERVER_ERRORS //p' "$out/come-back.txt")" 0
for office in $LEAVERS; do
  expect "$office after it came back" "$(admin live -c "SELECT s.status || ' ' || (SELECT string_agg(i.status || ':' || i.amount, ' ' ORDER BY i.id) FROM billing_invoice i WHERE i.office_id = s.office_id) FROM subscription s WHERE s.office_id = $office")" "ACTIVE PAID:19500 PAID:39000"
done
contract_choice | tee "$out/choice.txt"
change_seen=$(admin live -c "SELECT coalesce(max(id), 0) FROM audit.billing_change")
charges=$((charges + 1))
retry_at=$(admin live -c "SELECT coalesce(floor(extract(epoch FROM max(next_retry_at)))::bigint, 0) FROM billing_invoice WHERE office_id = 208 AND status = 'FAILED'")
if [ "$retry_at" -gt 0 ]; then round "the declined card is tried again" "$((retry_at + 120))" "$from_first"; else fail "the declined invoice has no retry time"; fi
charges=$((charges + 6))
round "the next month begins" "$(($(admin live -c "SELECT floor(extract(epoch FROM max(current_period_end)))::bigint FROM subscription WHERE office_id BETWEEN 206 AND 211") + 120))" "$from_first"
sleep 75
checks "the end"
echo "== what the next renewal changed for the offices that came back"
contract_choice
changed "$change_seen"

paid() { admin live -c "SELECT string_agg(i.status || ':' || i.amount, ' ' ORDER BY i.id) || ' attempts=' || (SELECT count(*) FROM billing_charge_attempt a JOIN billing_invoice x ON x.id = a.invoice_id WHERE x.office_id = $1) FROM billing_invoice i WHERE i.office_id = $1"; }
notices() { admin live -c "SELECT count(*) FROM notification WHERE $1"; }
for office in $LEAVERS; do expect "invoices of $office" "$(paid "$office")" "PAID:19500 PAID:39000 PAID:39000 attempts=3"; done
python3 "$here/resubscribe.py" later "$(host first)" "$(host next)" | tee "$out/later.txt"
expect "server errors shown to them a month later" "$(sed -n 's/^SERVER_ERRORS //p' "$out/later.txt")" 0
expect "invoices of 207" "$(paid 207)" "PAID:29500 PAID:59000 PAID:59000 attempts=3"
expect "invoices of 208" "$(paid 208)" "PAID:39500 PAID:79000 PAID:79000 attempts=4"
expect "invoices of 209" "$(paid 209)" "PAID:29500 PAID:59000 PAID:59000 attempts=3"
expect "notices of the coming price" "$(notices "office_id BETWEEN 206 AND 209 AND message LIKE '%그 전에 구독 화면에서 동의해%'")" 13
for office in 210 211; do
  expect "notices of the coming price for $office" "$(notices "office_id = $office AND message LIKE '%그 전에 구독 화면에서 동의해%'")" "$(notices "office_id = 206 AND message LIKE '%그 전에 구독 화면에서 동의해%'")"
done
for office in $LEAVERS; do
  expect "notice that $office ended without a charge" "$(notices "office_id = $office AND message LIKE '%정상 요금은 청구하지 않았습니다%'")" 1
done
expect "lease expiry notices" "$(notices "notification_type = 'CONTRACT_EXPIRY'")" 5
expect "lease followups" "$(admin live -c "SELECT count(*) FROM contract_followup_task")" 2
expect "cancellations sent to the provider" "$(grep -c ' cancel ' "$WORK/provider/calls" || true)" 0
expect "mails were sent" "$(admin live -c "SELECT count(*) > 10 AND count(*) = count(DISTINCT delivery_id) FROM audit.send_event")" t
admin live -c "SELECT '  mail ' || status || ' ' || coalesce(last_error_code, '') || ' ' || count(*) FROM notification_delivery GROUP BY status, last_error_code"
admin live -c "SELECT '  tried again ' || job_name || ' ' || status || ' ' || attempt_count || ' ' || coalesce(error_code, '') || ' x' || count(*) FROM system_job_run WHERE attempt_count > 1 OR status <> 'SUCCESS' GROUP BY job_name, status, attempt_count, error_code"
admin live -c "SELECT '  operator alert opened more than once ' || title || ' x' || count(*) FROM incident_log GROUP BY title HAVING count(*) > 1"
for role in first-operator next-operator first-member next-member; do
  docker logs "$role" 2>&1 | quiet | grep -E ' ERROR |Exception:' | grep -v RECON_ALERT | cut -c1-260 | sed "s/^/  ERRORS $role /" | head -8 || true
done
echo "== result $mode: ${#failures[@]} failed"
for item in ${failures[@]+"${failures[@]}"}; do echo "CHECK_FAIL $item"; done
[ "${#failures[@]}" -eq 0 ]
