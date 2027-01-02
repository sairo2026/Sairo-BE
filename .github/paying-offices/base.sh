#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/setup.sh" "$1" "$2"
admin postgres -c "CREATE ROLE boundary_migrator LOGIN NOINHERIT PASSWORD 'isolated-migrator'"
admin postgres -c "CREATE DATABASE prod OWNER boundary_migrator"
admin prod -c "CREATE EXTENSION pgcrypto"
admin prod < "$runtime/revoke-public.sql"
docker exec -i -e PGPASSWORD=isolated-admin \
  -e SAIRO_MEMBER_VERIFIER="$(SAIRO_SCRAM_PASSWORD=isolated-member python3 "$runtime/scram_verifier.py")" \
  -e SAIRO_OPERATOR_VERIFIER="$(SAIRO_SCRAM_PASSWORD=isolated-operator python3 "$runtime/scram_verifier.py")" \
  pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d prod < "$runtime/create-runtime-roles.sql"
step fresh prod 132 prod fresh
expect "schema of the production source" "$(state prod)" "132 0 sairo-split-grants-through=132 0"
admin prod < "$here/seed.sql"

echo "== the production source takes both first payments"
start prod MEMBER
healthy prod-member
docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}'
offices pay "$(address prod-member)"
docker stop -t 60 prod-member >/dev/null
docker logs prod-member 2>&1 | quiet > "$out/paid-prod-member.log"
docker rm prod-member >/dev/null
rows prod
expect "both offices paid" "$(rows prod | grep -c ' ACTIVE .*invoices=PAID:29500:FLAT-PRO-1-LPP50 attempts=1 ' || true)" 2
expect "period already reaches the end of the free months" "$(admin prod -c "SELECT count(*) FROM subscription s JOIN billing_launch_paid_promotion_benefit b ON b.office_id = s.office_id WHERE s.current_period_end = b.free_period_ends_at AND s.plan = 'SOLO'")" 2
expect "charges received by the provider" "$(sent)" 2
admin prod -c "INSERT INTO tax_document (billing_invoice_id, document_kind, status, approval_number, issued_on, supply_amount, vat_amount, recorded_by_operator_id)
  SELECT id, 'CASH_RECEIPT', 'ISSUED', 'SYNTHETIC-' || id, current_date, supply_amount, vat_amount, 901 FROM billing_invoice WHERE office_id = 202"
instant() { admin prod -c "SELECT floor(extract(epoch FROM $1))::bigint FROM billing_launch_paid_promotion_benefit"; }
{
  echo "paid=$(instant "max(paid_period_starts_at)")"
  echo "paid_end=$(instant "max(paid_period_ends_at)")"
  echo "free_end=$(instant "min(free_period_ends_at)")"
  echo "free_end_last=$(instant "max(free_period_ends_at)")"
  echo "first_mark=$(admin prod -c "SELECT left(md5(id::text), 6) FROM billing_flat_rate_contract WHERE office_id = 201")"
  echo "second_mark=$(admin prod -c "SELECT left(md5(id::text), 6) FROM billing_flat_rate_contract WHERE office_id = 202")"
} | tee "$WORK/paid.env"

echo "== upgrade with the first image, then the same database for the next image"
prepare first prod
step upgrade first 169 first || fail "upgrade"
expect "schema after the upgrade" "$(state first)" "169 0 sairo-split-grants-through=169 0"
prepare next first
docker stop -t 60 provider pg >/dev/null
sudo tar -C "$WORK" -czf "$WORK/state.tar.gz" pgdata provider lib paid.env
sudo chown "$(id -u)" "$WORK/state.tar.gz"
ls -l "$WORK/state.tar.gz"
echo "== result: ${#failures[@]} failed"
[ "${#failures[@]}" -eq 0 ]
