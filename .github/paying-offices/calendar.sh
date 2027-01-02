#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/setup.sh" "$1" "$2"
source "$here/paid.sh"

echo "== the same calendar on the three sources"
echo "gap between the two offices: $((free_end_last - free_end)) seconds"
charges=2
phase middle-of-free-months "$((paid_end + 45 * day))" none
phase before-consent-opens "$((free_end - 30 * day - 1500))" none
phase consent-opened "$((free_end_last - 30 * day + 120))" none second-owner
phase fourteen-days-left "$((free_end_last - 14 * day + 120))" none
phase seven-days-left "$((free_end_last - 7 * day + 120))" none
phase one-day-left "$((free_end_last - day + 120))" none
for version in prod first next; do
  expect "$version: one charge, nobody stopped until the last day" "$(rows "$version" | grep -c ' ACTIVE .*invoices=PAID:29500:FLAT-PRO-1-LPP50 attempts=1 ')" 2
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
