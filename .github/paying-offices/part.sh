#!/usr/bin/env bash
set -euo pipefail
part=$3 version=$4
source "$(dirname -- "${BASH_SOURCE[0]}")/setup.sh" "$1" "$2"
source "$WORK/paid.env"
day=86400 charges=2 gone=none
member="$version-member"
schema=169
[ "$version" = prod ] && schema=132
expect "schema" "$(state "$version")" "$schema 0 sairo-split-grants-through=$schema 0"
sed -e "s/@FIRST@/$first_mark/g" -e "s/@SECOND@/$second_mark/g" "$here/paying-offices.sql" > "$WORK/query.sql"
query() {
  admin "$version" < "$WORK/query.sql" | tee "$WORK/query.txt"
  expect "$1: the query passes" "$(grep -c '|통과$' "$WORK/query.txt" || true) $(grep -c '|멈춤$' "$WORK/query.txt" || true) $(grep -c '^end reached' "$WORK/query.txt" || true)" "3 0 1"
}
query "starting data"
{ grep '^Q3' "$WORK/query.txt"; rows "$version"; } > "$out/start.same"
for change in "status = 'SUSPENDED', suspended_at = now()" "status = 'PAST_DUE_GRACE', past_due_since = now()" \
  "status = 'PAST_DUE_RESTRICTED', past_due_since = now()" "status = 'ENDED', ended_at = now()"; do
  { echo "BEGIN; SET LOCAL session_replication_role = replica; UPDATE subscription SET $change WHERE office_id = 202;"
    cat "$WORK/query.sql"; echo "ROLLBACK;"; } | admin "$version" > "$WORK/stopped.txt"
  expect "the query stops after ${change%%,*}" \
    "$(grep -c '^Q1.*|1|멈춤$' "$WORK/stopped.txt" || true) $(grep '^Q2' "$WORK/stopped.txt" | grep -c '|멈춤$' || true) $(grep '^Q2' "$WORK/stopped.txt" | grep -c '|통과$' || true)" "1 1 1"
done

clock() {
  local target=$1 seen
  move_clock "$((target - $(date +%s)))"
  seen=$(admin postgres -c "SELECT floor(extract(epoch FROM clock_timestamp()))::bigint")
  began=$(admin postgres -c "SELECT clock_timestamp()")
  [ $((seen - target)) -ge 0 ] && [ $((seen - target)) -lt 30 ] || { echo "the clock did not move: $began"; exit 1; }
}
batch() {
  docker rm -f "$version-operator" >/dev/null 2>&1 || true
  start "$version" OPERATOR
  healthy "$version-operator" || return 1
  for _ in $(seq 180); do
    if [ -n "$(admin "$version" -c "SELECT 1 FROM shedlock WHERE name = 'billing-cycle' AND locked_at >= '$began' AND lock_until < locked_at + interval '10 minutes'")" ]; then
      docker stop -t 30 "$version-operator" >/dev/null
      docker logs "$version-operator" 2>&1 | quiet > "$out/$1-operator.log"
      return 0
    fi
    sleep 1
  done
  docker logs "$version-operator" 2>&1 | quiet | tail -60
  echo "no billing cycle finished"
  return 1
}
look() {
  offices capture "$(address "$member")" "$out/$1.json" || { fail "$1 was not read"; return 0; }
  offices check "$out/$1.json" "$1" "$2" || failures+=("$1")
}
records() {
  admin "$version" -c "SELECT (SELECT count(*) FROM billing_flat_rate_paid_consent) || ' ' || (SELECT count(*) FROM subscription_purchase_consent)
    || ' ' || (SELECT count(*) FROM terms_agreement) || ' ' || (SELECT count(*) FROM notification)
    || ' ' || (SELECT md5(string_agg(s::text, ',' ORDER BY s.id)) FROM subscription s)"
}
phase() {
  local label=$1 at=$2 ended=$3 person before
  shift 3
  clock "$at"
  echo "== $label, clock $(admin postgres -c "SELECT to_char(now() AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI')")"
  look "$label-before-the-batch" "$gone"
  batch "$label" || { fail "$label batch"; return 0; }
  gone=$ended
  look "$label" "$ended"
  for person in "$@"; do
    if [ "$version" != prod ]; then
      before=$(records)
      if offices consent-without-card "$(address "$member")" "$person"; then pass "$label consent without the card time is refused"; else fail "$label consent without the card time"; fi
      expect "$label: nothing was recorded by the refused consent" "$(records)" "$before"
    fi
    if offices consent "$(address "$member")" "$person"; then pass "$label consent of $person"; else fail "$label consent of $person"; fi
  done
  rows "$version" | tee "$out/$label.same"
  expect "$label: charges received by the provider" "$(sent)" "$charges"
}
keep() {
  admin postgres -c "DROP DATABASE IF EXISTS keep" -c "ALTER DATABASE $version ALLOW_CONNECTIONS false" \
    -c "SELECT count(pg_terminate_backend(pid, 5000)) FROM pg_stat_activity WHERE datname = '$version'" \
    -c "CREATE DATABASE keep TEMPLATE $version" -c "ALTER DATABASE $version ALLOW_CONNECTIONS true" >/dev/null
}
restore() {
  admin postgres -c "DROP DATABASE $version WITH (FORCE)"
  prepare "$version" keep
}
refunds() {
  local label=$1
  keep
  clock "$2"
  echo "== $label, clock $(admin postgres -c "SELECT to_char(now() AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI')")"
  if offices refunds "$(address "$member")" "$out/$label.json"; then pass "$label were requested"; else fail "$label"; fi
  admin "$version" -c "SELECT office_id || ' ' || reason_code || ' ' || status || ' ' || coalesce(refund_amount::text, '-') FROM refund_request ORDER BY id" > "$out/$label.same"
  expect "$label: cancellations sent to the provider" "$(grep -c ' cancel ' "$WORK/provider/calls" || true)" 0
  restore
}
members() {
  expect "members of both offices" "$(admin "$version" -c "SELECT string_agg(n::text, ' ' ORDER BY office_id) FROM (SELECT office_id, count(*) AS n FROM office_membership WHERE status = 'APPROVED' AND office_id IN (201, 202) GROUP BY office_id) v")" "3 3"
}
ends() {
  expect "without consent it ends without a charge" "$(rows "$version" | grep -c "^$1 ENDED .*invoices=PAID:29500:FLAT-PRO-1-LPP50 attempts=1 " || true)" 1
  expect "with consent the normal price is charged once" "$(rows "$version" | grep -c "^$2 ACTIVE .*invoices=PAID:29500:FLAT-PRO-1-LPP50,PAID:59000:FLAT-PRO-1 attempts=2 " || true)" 1
}

clock "$((paid + 3600))"
start "$version" MEMBER
healthy "$member"
docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}'
case "$part" in
  watch)
    phase today "$((paid + 3600))" none
    offices staff "$(address "$member")" "$out/staff.json" || failures+=("staff")
    members
    look after-staff none
    phase paid-month-over "$((paid_end + 120))" none
    phase minutes-left "$((free_end - 1500))" none
    ;;
  money)
    refunds refunds-today "$((paid + 3600))"
    clock "$((paid + 7200))"
    offices staff "$(address "$member")" "$out/staff.json" || failures+=("staff")
    members
    offices change "$(address "$member")" "$out/change.json" || failures+=("change")
    expect "old card deleted at the provider" "$(grep -c ' delete ' "$WORK/provider/calls" || true)" 1
    query "after the changes"
    phase after-changes "$((paid + 10800))" none
    refunds refunds-in-free-months "$((paid_end + 45 * day))"
    phase consent-opened "$((free_end_last - 30 * day + 120))" none second-owner
    charges=3
    phase free-months-over "$((free_end_last + 120))" first
    phase next-day "$((free_end_last + day))" first
    ends 201 202
    ;;
  calendar)
    phase middle-of-free-months "$((paid_end + 45 * day))" none
    phase before-consent-opens "$((free_end - 30 * day - 1500))" none
    phase consent-opened "$((free_end_last - 30 * day + 120))" none first-owner
    phase fourteen-days-left "$((free_end_last - 14 * day + 120))" none
    phase seven-days-left "$((free_end_last - 7 * day + 120))" none
    phase one-day-left "$((free_end_last - day + 120))" none
    expect "notices with and without consent" "$(rows "$version" | grep -o 'notices=[0-9]*' | tr '\n' ' ')" "notices=1 notices=4 "
    charges=3
    phase free-months-over "$((free_end_last + 120))" second
    phase next-day "$((free_end_last + day))" second
    ends 202 201
    admin "$version" -c "SELECT 'NOTICE ' || office_id || ' ' || to_char(created_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD') || ' ' || notification_type || ' ' || left(message, 120) FROM notification WHERE office_id IN (201, 202) ORDER BY id"
    ;;
esac
echo "== result: ${#failures[@]} failed"
if [ "${#failures[@]}" -gt 0 ]; then printf 'FAILED %s\n' "${failures[@]}"; fi
[ "${#failures[@]}" -eq 0 ]
