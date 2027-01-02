offices() { python3 "$here/offices.py" "$@"; }

echo "== the production source takes both first payments"
clock "$(date +%s)"
start prod MEMBER
healthy prod-member || exit 1
offices pay "$(address prod-member)"
offices capture "$(address prod-member)" "$out/before-prod.json"
rows prod
docker stop -t 60 prod-member >/dev/null
docker logs prod-member > "$out/paid-prod-member.log" 2>&1
docker rm prod-member >/dev/null
expect "both offices paid" "$(rows prod | grep -c ' ACTIVE .*invoices=PAID:29500:FLAT-PRO-1-LPP50 attempts=1 ')" 2
expect "period already reaches the end of the free months" "$(admin prod -c "SELECT count(*) FROM subscription s JOIN billing_launch_paid_promotion_benefit b ON b.office_id = s.office_id WHERE s.current_period_end = b.free_period_ends_at AND s.plan = 'SOLO'")" 2
instant() { admin prod -c "SELECT floor(extract(epoch FROM $1))::bigint FROM billing_launch_paid_promotion_benefit"; }

if declare -F after_payment >/dev/null; then after_payment; fi

echo "== upgrade with the first image, then the same database for the next image"
prepare first prod
step upgrade first 169 first || fail "upgrade"
expect "schema after the upgrade" "$(state first)" "169 0 sairo-split-grants-through=169 0"
prepare next first
paid_end=$(instant "max(paid_period_ends_at)")
free_end=$(instant "min(free_period_ends_at)")
free_end_last=$(instant "max(free_period_ends_at)")
day=86400
launch prod first next
phase() {
  local label=$1 at=$2 ended=$3 version person
  shift 3
  clock "$at"
  echo "== $label, clock $(admin postgres -c "SELECT to_char(now() AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI')")"
  cycle prod first next
  for version in prod first next; do
    offices capture "$(address "$version-member")" "$out/$label-$version.json"
    offices check "$out/$label-$version.json" "$label $version" "$ended" || failures+=("$label $version")
    for person in "$@"; do
      offices consent "$(address "$version-member")" "$person" || fail "$label $version consent of $person"
    done
    echo "ROWS $label $version"
    rows "$version"
  done
  offices compare "$out/$label-prod.json" "$out/$label-first.json" "$label prod->first"
  offices compare "$out/$label-prod.json" "$out/$label-next.json" "$label prod->next"
  expect "$label charges received by the provider" "$(sent)" "$charges"
}
