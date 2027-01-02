#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/setup.sh" "$1" "$2"
after_payment() {
  admin prod -c "INSERT INTO tax_document (billing_invoice_id, document_kind, status, approval_number, issued_on, supply_amount, vat_amount, recorded_by_operator_id)
    SELECT id, 'CASH_RECEIPT', 'ISSUED', 'SYNTHETIC-' || id, current_date, supply_amount, vat_amount, 901 FROM billing_invoice WHERE office_id = 202"
}
source "$here/paid.sh"
versions=(prod first next)
keep() {
  local version
  for version in "${versions[@]}"; do
    admin postgres -c "DROP DATABASE IF EXISTS keep_$version" -c "ALTER DATABASE $version ALLOW_CONNECTIONS false" \
      -c "SELECT count(pg_terminate_backend(pid, 5000)) FROM pg_stat_activity WHERE datname = '$version'" \
      -c "CREATE DATABASE keep_$version TEMPLATE $version" -c "ALTER DATABASE $version ALLOW_CONNECTIONS true" >/dev/null
  done
}
restore() {
  local version
  for version in "${versions[@]}"; do
    admin postgres -c "DROP DATABASE $version WITH (FORCE)"
    prepare "$version" "keep_$version"
  done
}
against_prod() {
  offices compare "$out/$1-prod.json" "$out/$1-first.json" "$1 prod->first"
  offices compare "$out/$1-prod.json" "$out/$1-next.json" "$1 prod->next"
}
refund_phase() {
  local label=$1 at=$2 version
  keep
  clock "$at"
  echo "== $label, clock $(admin postgres -c "SELECT to_char(now() AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI')")"
  for version in "${versions[@]}"; do
    echo "-- $version"
    offices refunds "$(address "$version-member")" "$out/$label-$version.json"
  done
  against_prod "$label"
  for version in first next; do
    expect "$label: refund rows of $version equal the production source" \
      "$(admin "$version" -c "SELECT string_agg(office_id || ':' || reason_code || ':' || status || ':' || coalesce(refund_amount::text, '-'), ' ' ORDER BY id) FROM refund_request")" \
      "$(admin prod -c "SELECT string_agg(office_id || ':' || reason_code || ':' || status || ':' || coalesce(refund_amount::text, '-'), ' ' ORDER BY id) FROM refund_request")"
  done
  expect "$label: cancellations sent to the provider" "$(grep -c ' cancel ' "$WORK/provider/calls" || true)" 0
  restore
}

charges=2
refund_phase refunds-today "$(($(date +%s) + 60))"

echo "== staff, cancellation and card in the paid month"
clock "$(($(date +%s) + 120))"
deleted=$(grep -c ' delete ' "$WORK/provider/calls" || true)
for version in "${versions[@]}"; do
  echo "-- $version"
  offices act "$(address "$version-member")" "$out/actions-$version.json" || fail "actions $version"
  expect "$version: members of both offices" "$(admin "$version" -c "SELECT string_agg(n::text, ' ' ORDER BY office_id) FROM (SELECT office_id, count(*) AS n FROM office_membership WHERE status = 'APPROVED' AND office_id IN (201, 202) GROUP BY office_id) v")" "3 3"
done
against_prod actions
expect "old cards deleted at the provider" "$(($(grep -c ' delete ' "$WORK/provider/calls" || true) - deleted))" 3
phase after-actions "$(($(date +%s) + 600))" none

refund_phase refunds-in-free-months "$((paid_end + 45 * day))"
phase consent-opened "$((free_end_last - 30 * day + 120))" none first-owner second-owner
charges=8
phase free-months-over "$((free_end_last + 120))" none
phase next-day "$((free_end_last + day))" none
for version in "${versions[@]}"; do
  expect "$version: three members, the new card and the withdrawn cancellation still pay 59,000 once" \
    "$(rows "$version" | grep -c ' ACTIVE .*invoices=PAID:29500:FLAT-PRO-1-LPP50,PAID:59000:FLAT-PRO-1 attempts=2 ')" 2
done
cp "$WORK/provider/calls" "$out/provider.calls"
echo "== result: ${#failures[@]} failed"
if [ "${#failures[@]}" -gt 0 ]; then printf 'CHECK_FAIL %s\n' "${failures[@]}"; fi
[ "${#failures[@]}" -eq 0 ]
