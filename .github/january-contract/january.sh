#!/usr/bin/env bash
set -euo pipefail
mode=$3
source "$(dirname -- "${BASH_SOURCE[0]}")/setup.sh" "$1" "$2"
day=86400 charges=0 image=prod
clock() {
  local target=$1 seen
  move_clock "$((target - $(date +%s)))"
  seen=$(admin postgres -c "SELECT floor(extract(epoch FROM clock_timestamp()))::bigint")
  began=$(admin postgres -c "SELECT clock_timestamp()")
  [ $((seen - target)) -ge 0 ] && [ $((seen - target)) -lt 30 ] || { echo "the clock did not move: $began"; exit 1; }
  echo "  clock $(admin postgres -c "SELECT to_char(now() AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI')")"
}
serve() {
  if docker inspect "$image-member" > /dev/null 2>&1; then
    docker stop -t 60 "$image-member" > /dev/null
    docker logs "$image-member" 2>&1 | quiet > "$out/$1-before-$image-member.log"
    docker rm "$image-member" > /dev/null
  fi
  image=$2
  start "$image" MEMBER
  healthy "$image-member"
  echo "== $1: requests go to $image"
}
here_now() { address "$image-member"; }
unlocked() {
  local left
  for _ in $(seq 90); do
    left=$(admin live -c "SELECT coalesce((SELECT ceil(extract(epoch FROM lock_until - timezone('utc', now())))::int FROM shedlock WHERE name = 'billing-cycle'), 0)")
    if [ "$left" -le 0 ]; then return 0; fi
    sleep 1
  done
  echo "  the lock of the previous billing cycle did not end, ${left}s left"
  return 1
}
batch() {
  unlocked || return 1
  began=$(admin postgres -c "SELECT clock_timestamp()")
  docker rm -f "$image-operator" > /dev/null 2>&1 || true
  start "$image" OPERATOR
  healthy "$image-operator" || return 1
  for _ in $(seq 180); do
    if [ -n "$(admin live -c "SELECT 1 FROM shedlock WHERE name = 'billing-cycle' AND locked_at >= '$began' AND lock_until < locked_at + interval '10 minutes'")" ]; then
      docker stop -t 30 "$image-operator" > /dev/null
      docker logs "$image-operator" 2>&1 | quiet > "$out/$1-operator.log"
      echo "  billing cycle finished on $image"
      return 0
    fi
    sleep 1
  done
  docker logs "$image-operator" 2>&1 | quiet | tail -60
  return 1
}
cycle() {
  local label=$1 text=$2 wanted=$3
  if batch "$label"; then
    pass "$label: a whole billing cycle ran on $image"
    expect "$text" "$(sent)" "$wanted"
  else
    fail "$label: no billing cycle ran on $image, charges were not judged"
  fi
}
look() {
  offices capture "$(here_now)" "$out/$1.json" || { fail "$1 was not read"; return 0; }
  offices check "$out/$1.json" "$1" "$2" "${3:-}" || failures+=("$1")
}
terms() {
  admin live -c "SELECT md5(coalesce(string_agg(v, ',' ORDER BY v), '')) || ' ' || count(*) FROM (
    SELECT to_jsonb(c)::text AS v FROM billing_flat_rate_contract c
    UNION ALL SELECT to_jsonb(b)::text FROM billing_launch_paid_promotion_benefit b
    UNION ALL SELECT to_jsonb(i)::text FROM billing_invoice i WHERE i.status = 'PAID'
    UNION ALL SELECT to_jsonb(p)::text FROM billing_flat_rate_paid_consent p
    UNION ALL SELECT to_jsonb(r)::text FROM billing_launch_paid_promotion_policy_revision r) x"
}
benefits() {
  admin live -c "SELECT b.office_id || ' first=' || c.promotion_first_amount_won || ' monthly=' || c.monthly_amount_won || ' free=' || c.promotion_free_months
      || ' paid_from=' || to_char(b.paid_period_starts_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS')
      || ' free_until=' || to_char(b.free_period_ends_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS')
      || ' months_ok=' || (b.free_period_ends_at = ((b.paid_period_starts_at AT TIME ZONE 'Asia/Seoul') + make_interval(months => 1 + c.promotion_free_months)) AT TIME ZONE 'Asia/Seoul')
      || ' access_ok=' || (s.current_period_end >= b.free_period_ends_at)
    FROM billing_launch_paid_promotion_benefit b JOIN billing_flat_rate_contract c ON c.id = b.contract_id JOIN subscription s ON s.office_id = b.office_id ORDER BY b.office_id"
}
back_to_first() {
  local kept
  kept=$(terms)
  serve "$1" first
  expect "$1: contracts, benefits, paid invoices, consents and policies are unchanged" "$(terms)" "$kept"
  look "$1" none "${3:-}"
  offices compare "$out/$2.json" "$out/$1.json" "$1 next->first" "$4" || failures+=("$1 next->first")
  cycle "$1" "$1: nothing was charged again" "$charges"
  expect "$1: contracts are unchanged after the billing cycle" "$(terms)" "$kept"
}
has() { expect "$1" "$(rows live | grep -cE "$2" || true)" "${3:-1}"; }

admin postgres -c "CREATE ROLE boundary_migrator LOGIN NOINHERIT PASSWORD '$MIGRATOR_WORD'"
admin postgres -c "CREATE DATABASE live OWNER boundary_migrator"
admin live -c "CREATE EXTENSION pgcrypto"
admin live < "$runtime/revoke-public.sql"
docker exec -i -e PGPASSWORD="$ADMIN_WORD" \
  -e SAIRO_MEMBER_VERIFIER="$(SAIRO_SCRAM_PASSWORD=$MEMBER_WORD python3 "$runtime/scram_verifier.py")" \
  -e SAIRO_OPERATOR_VERIFIER="$(SAIRO_SCRAM_PASSWORD=$OPERATOR_WORD python3 "$runtime/scram_verifier.py")" \
  pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d live < "$runtime/create-runtime-roles.sql"
step fresh prod 132 live fresh
expect "schema of the released source" "$(state live)" "132 0 sairo-split-grants-through=132 0"
admin live -v word="$PERSON_WORD" < "$here/seed.sql"
serve "released" prod
offices sign "$(here_now)" first-owner:PRO:pay second-owner:PRO:pay
charges=2
expect "charges after the older contracts" "$(sent)" "$charges"
docker stop -t 60 prod-member > /dev/null
step upgrade first 169 live || fail "upgrade"
expect "schema after the upgrade" "$(state live)" "169 0 sairo-split-grants-through=169 0"

serve "next" next
admin live < "$here/january.sql"
offices sign "$(here_now)" january-personal:PERSONAL:pay january-pro:PRO:pay january-business:BUSINESS:pay january-waiting:PRO:wait
charges=5
expect "charges after the new contracts" "$(sent)" "$charges"
benefits | tee "$out/benefits-next.txt"
expect "older and new contracts" "$(sed -E 's/ paid_from.*//' "$out/benefits-next.txt" | tr '\n' ';')" \
  "201 first=29500 monthly=59000 free=3;202 first=29500 monthly=59000 free=3;206 first=19500 monthly=39000 free=1;207 first=29500 monthly=59000 free=1;208 first=39500 monthly=79000 free=1;"
expect "free months and access" "$(grep -c 'months_ok=true access_ok=true' "$out/benefits-next.txt")" 5
cycle next "nothing was charged again on next" "$charges"
if [ "$mode" = back ]; then
  offices capture "$(here_now)" "$out/next-paid.json"
  back_to_first returned next-paid january-waiting 12
fi
offices later-payment "$(here_now)" january-waiting
charges=6
expect "charge of the contract that waited" "$(sent)" "$charges"
benefits | tee "$out/benefits-all.txt"
expect "the contract that waited" "$(grep '^209' "$out/benefits-all.txt" | sed -E 's/ paid_from.*(months_ok)/ \1/')" "209 first=29500 monthly=59000 free=1 months_ok=true access_ok=true"
admin live -c "SELECT 'PERIOD ' || i.office_id || ' ' || i.status || ' starts ' || round(extract(epoch FROM i.paid_at - b.paid_period_starts_at))::text || 's before it was paid, service_period_end ' || CASE WHEN i.service_period_end IS NULL THEN 'none' ELSE 'kept' END
  FROM billing_invoice i JOIN billing_launch_paid_promotion_benefit b ON b.office_id = i.office_id WHERE i.status = 'PAID' ORDER BY i.office_id"
look all-paid none
{ rows live | grep '^20[1678]'; } > "$out/all-paid.same"

read -r free_end free_first older_end < <(admin live -F ' ' -c "SELECT floor(extract(epoch FROM max(free_period_ends_at) FILTER (WHERE office_id > 205)))::bigint,
  floor(extract(epoch FROM min(free_period_ends_at) FILTER (WHERE office_id > 205)))::bigint,
  floor(extract(epoch FROM min(free_period_ends_at) FILTER (WHERE office_id < 205)))::bigint FROM billing_launch_paid_promotion_benefit")
[ "$older_end" -gt "$((free_end + 3 * day))" ]
echo "== the renewal consent opens"
clock "$((free_end - 30 * day + 120))"
cycle consent-opened "no charge when the consent opens" "$charges"
for person in january-pro january-business january-waiting; do
  if offices consent "$(here_now)" "$person"; then pass "renewal consent of $person on $image"; else fail "renewal consent of $person on $image"; fi
done
look consent-recorded none
expect "no charge before the free month ends" "$(sent)" "$charges"
if [ "$mode" = back_late ]; then back_to_first returned consent-recorded "" 16; fi
echo "== the free month is over"
clock "$((free_first - 1500))"
look minutes-left none
clock "$((free_end + 120))"
charges=9
cycle over "the normal price was charged once for each consent" "$charges"
rows live | tee "$out/over.txt"
has "january-personal without the consent ends without a charge" '^206 ENDED .*invoices=PAID:19500:[^ ,]* attempts=1 '
has "january-pro renews on $image" '^207 ACTIVE .*invoices=PAID:29500:[^ ,]*,PAID:59000:[^ ,]* attempts=2 '
has "january-business renews on $image" '^208 ACTIVE .*invoices=PAID:39500:[^ ,]*,PAID:79000:[^ ,]* attempts=2 '
has "january-waiting renews on $image" '^209 ACTIVE .*invoices=PAID:29500:[^ ,]*,PAID:59000:[^ ,]* attempts=2 '
has "older contracts are still free" '^20[12] ACTIVE .*invoices=PAID:29500:[^ ,]* attempts=1 ' 2
look over january-personal
clock "$((free_end + day))"
cycle next-day "nothing was charged again the next day" "$charges"
if [ "$mode" != stay ]; then
  kept=$(terms)
  serve "forward again" next
  expect "forward again: contracts, benefits, paid invoices, consents and policies are unchanged" "$(terms)" "$kept"
  look forward-again january-personal
  kept_from=next-paid without=january-waiting
  if [ "$mode" = back_late ]; then kept_from=consent-recorded without=; fi
  offices period "$out/$kept_from.json" "$out/forward-again.json" "first paid periods after going forward again" "$without" \
    || failures+=("first paid periods after going forward again")
  admin live -c "SELECT 'PERIOD_IN_DB ' || office_id || ' invoice ' || id || ' ' || status || ' ' || amount || ' paid ' || to_char(paid_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI') || ' end ' || coalesce(to_char(service_period_end AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI'), 'none') FROM billing_invoice ORDER BY office_id, id"
  cycle forward-again "forward again: nothing was charged again" "$charges"
fi
rows live | grep '^20[1678]' | sed 's/notices=.*//' | tee "$out/end.same"
expect "cancellations sent to the provider" "$(grep -c ' cancel ' "$WORK/provider/calls" || true)" 0
for log in "$out"/*.log; do grep -HnE ' ERROR |Exception:' "$log" | cut -c1-260 | sed "s#^$out/#  ERRORS #" | head -5 || true; done
echo "== result $mode: ${#failures[@]} failed"
for item in ${failures[@]+"${failures[@]}"}; do echo "CHECK_FAIL $item"; done
[ "${#failures[@]}" -eq 0 ]
