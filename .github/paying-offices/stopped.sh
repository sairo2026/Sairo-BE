#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/setup.sh" "$1" "$2"
source "$here/paid.sh"

echo "== the query that will be read at every step"
readonly first_mark=$(admin prod -c "SELECT left(md5(id::text), 6) FROM billing_flat_rate_contract WHERE office_id = 201")
readonly second_mark=$(admin prod -c "SELECT left(md5(id::text), 6) FROM billing_flat_rate_contract WHERE office_id = 202")
sed -e "s/@FIRST@/$first_mark/g" -e "s/@SECOND@/$second_mark/g" "$here/paying-offices.sql" > "$WORK/query.sql"
for version in prod first next; do
  admin "$version" < "$WORK/query.sql" | tee "$out/query-$version.txt"
  expect "query on $version passes" "$(grep -c '|통과$' "$out/query-$version.txt")" 3
  expect "query on $version has no stop" "$(grep -c '|멈춤$' "$out/query-$version.txt" || true)" 0
  expect "query on $version reaches the end" "$(grep -c '^end reached' "$out/query-$version.txt")" 1
  expect "hashes of $version" "$(grep '^Q3' "$out/query-$version.txt")" "$(grep '^Q3' "$out/query-prod.txt")"
  for change in "status = 'SUSPENDED', suspended_at = now()" "status = 'PAST_DUE_GRACE', past_due_since = now()" \
    "status = 'PAST_DUE_RESTRICTED', past_due_since = now()" "status = 'ENDED', ended_at = now()"; do
    { echo "BEGIN; SET LOCAL session_replication_role = replica; UPDATE subscription SET $change WHERE office_id = 202;"
      cat "$WORK/query.sql"; echo "ROLLBACK;"; } | admin "$version" > "$out/stopped.txt"
    expect "query on $version after ${change%%,*}" \
      "$(grep -c '^Q1.*|1|멈춤$' "$out/stopped.txt" || true) $(grep '^Q2' "$out/stopped.txt" | grep -c '|멈춤$' || true) $(grep '^Q2' "$out/stopped.txt" | grep -c '|통과$' || true)" "1 1 1"
  done
done

echo "== the same calendar on the three sources"
echo "gap between the two offices: $((free_end_last - free_end)) seconds"
charges=2
phase today "$(($(date +%s) + 60))" none
phase paid-month-over "$((paid_end + 120))" none
phase middle-of-free-months "$((paid_end + 45 * day))" none
phase before-consent-opens "$((free_end - 30 * day - 1500))" none
phase consent-opened "$((free_end_last - 30 * day + 120))" none second-owner
phase fourteen-days-left "$((free_end_last - 14 * day + 120))" none
phase seven-days-left "$((free_end_last - 7 * day + 120))" none
phase one-day-left "$((free_end_last - day + 120))" none
phase minutes-left "$((free_end - 1500))" none
for version in prod first next; do
  expect "$version: one charge, nobody stopped until the last minutes" "$(rows "$version" | grep -c ' ACTIVE .*invoices=PAID:29500:FLAT-PRO-1-LPP50 attempts=1 ')" 2
  expect "$version: notices without and with consent" "$(rows "$version" | grep -o 'notices=[0-9]*' | tr '\n' ' ')" "notices=4 notices=1 "
done
charges=5
phase free-months-over "$((free_end_last + 120))" first-ended
phase next-day "$((free_end_last + day))" first-ended
for version in prod first next; do
  expect "$version: without consent it ends without a charge" "$(rows "$version" | grep -c '^201 ENDED .*invoices=PAID:29500:FLAT-PRO-1-LPP50 attempts=1 ')" 1
  expect "$version: with consent the normal price is charged once" "$(rows "$version" | grep -c '^202 ACTIVE .*invoices=PAID:29500:FLAT-PRO-1-LPP50,PAID:59000:FLAT-PRO-1 attempts=2 ')" 1
  admin "$version" -c "SELECT 'NOTICE $version ' || office_id || ' ' || to_char(created_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD') || ' ' || notification_type || ' ' || left(message, 120) FROM notification WHERE office_id IN (201, 202) AND notification_type <> 'TASK' ORDER BY id"
done
cp "$WORK/provider/calls" "$out/provider.calls"
echo "== result: ${#failures[@]} failed"
if [ "${#failures[@]}" -gt 0 ]; then printf 'CHECK_FAIL %s\n' "${failures[@]}"; fi
[ "${#failures[@]}" -eq 0 ]
