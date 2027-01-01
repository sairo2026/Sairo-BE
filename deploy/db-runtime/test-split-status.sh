#!/usr/bin/env bash
# Exercise failure handling without a database. Fail if apply gets as far as writing grants.
set -euo pipefail
source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
workdir=$(mktemp -d)
trap 'rm -rf -- "$workdir"' EXIT
cp "$source_dir"/*.sql "$source_dir"/split-apply.sh "$workdir"/
for file in "$workdir"/*-v*.sql; do
    [[ "${file##*/}" =~ -v([0-9]+) ]]
    if (( 10#${BASH_REMATCH[1]} > 149 )); then rm -- "$file"; fi
done
export PGHOST=invalid.invalid PGDATABASE=boundary_test SAIRO_PSQL=local
export SAIRO_DB_MIGRATOR_USER=isolated SAIRO_DB_MIGRATOR_PASSWORD=isolated
psql() {
    local statement
    IFS= read -r -d '' statement || :
    case "$statement" in
        *'-- split-migration: V'*)
            statement=${statement#*'-- split-migration: V'}
            [[ "$mock_added_bad" == "${statement%%__*}" ]] && echo f || echo t ;;
        *'-- step of added '*)
            statement=${statement#*'-- step of added '}
            echo "${statement%%$'\n'*}" >> "$mock_steps" ;;
        *'max(version::int)'*) echo "$mock_info"; return "$mock_info_rc" ;;
        *"version = '129'"*) echo "$mock_history"; return "$mock_history_rc" ;;
        *'internal_test_office_application'*) echo "$mock_acl"; return "$mock_acl_rc" ;;
        *'sairo_guard_visit_customer_attachment'*) echo "$mock_visit"; return "$mock_visit_rc" ;;
        *'import_permission_event'*) echo "$mock_permission"; return "$mock_permission_rc" ;;
        *"AND version = '13"[3-8]"'"*|*"success AND version = '13"[3-8]"'"*)
            echo "$mock_property"; return "$mock_property_rc" ;;
        *"success AND version = '139'"*|*"success AND version = '14"[0-5]"'"*)
            echo "$mock_import"; return "$mock_import_rc" ;;
        *'billing_guard_launch_paid_promotion_benefit'*) echo "$mock_period"; return "$mock_period_rc" ;;
        *'ix_contract_active_office_count'*) echo "$mock_count"; return "$mock_count_rc" ;;
        *'service_period_end'*) echo "$mock_service_end"; return "$mock_service_end_rc" ;;
        *'work_edit_event'*) echo "$mock_edit"; return "$mock_edit_rc" ;;
        *'runtime'*|*'role'*)
            if [[ "$mock_mode" == apply ]]; then echo UNEXPECTED_SQL >&2; return 9; fi
            echo t ;;
        *) echo UNEXPECTED_SQL >&2; return 9 ;;
    esac
}
export -f psql
export mock_mode mock_history mock_history_rc mock_acl mock_acl_rc
export mock_info='130|3|1|1|1|1|1|1|1|1|1' mock_info_rc=0
export mock_visit=t mock_visit_rc=0 mock_permission=t mock_permission_rc=0
export mock_property=t mock_property_rc=0 mock_import=t mock_import_rc=0
export mock_edit=t mock_edit_rc=0 mock_period=t mock_period_rc=0
export mock_count=t mock_count_rc=0
export mock_service_end=t mock_service_end_rc=0
export mock_added="" mock_added_bad="" mock_steps="$workdir/steps"
trials=0
trial() {
    local expected=$2 output actual
    mock_mode=$1 mock_history=$3 mock_history_rc=$4 mock_acl=$5 mock_acl_rc=$6
    # Preserve the original V129/V130 boundary cases, filling in later versions
    # as absent and including the maximum successful schema in the same row.
    case "$mock_history" in
        '0|0') mock_history='0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|128' ;;
        '0|1'|'0|2'|'1|0'|'1|1') mock_history="$mock_history|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|130" ;;
    esac
    # Earlier snapshots predate V146. Insert the empty V146 slot before the failure count.
    if [[ "$mock_history" =~ ^([0-9][|]){17}[0-9][|][0-9]+$ ]]; then
        local prefix="${mock_history%|*|*}"
        mock_history="$prefix|0|${mock_history#"$prefix"|}"
    fi
    if [[ "$mock_history" =~ ^([0-9][|]){18}[0-9][|][0-9]+$ ]]; then
        local prev="${mock_history%|*|*}"
        mock_history="$prev|0|${mock_history#"$prev"|}"
    fi
    if [[ "$mock_history" =~ ^([0-9][|]){19}[0-9][|][0-9]+$ ]]; then
        local prior="${mock_history%|*|*}"
        mock_history="$prior|0|${mock_history#"$prior"|}"
    fi
    if [[ "$mock_history" =~ ^([0-9][|]){20}[0-9][|][0-9]+$ ]]; then
        local v148="${mock_history%|*|*}"
        mock_history="$v148|0|${mock_history#"$v148"|}"
    fi
    if [[ "$mock_history" == *$'\n'* ]]; then
        mock_history="${mock_history/$'\n'/|$mock_added$'\n'}"
    elif [[ -n "$mock_history" ]]; then
        mock_history+="|$mock_added"
    fi
    trials=$((trials + 1))
    if output=$(bash "$workdir/split-apply.sh" "$mock_mode" 2>&1); then
        actual=ok
    else
        actual=failed
    fi
    if [[ "$actual" != "$expected" || "$output" == *UNEXPECTED_SQL* ]]; then
        echo "Unexpected migration guard result for $*" >&2
        exit 1
    fi
}
for mode in apply verify; do
    trial "$mode" failed '' 3 t 0
    trial "$mode" failed '' 0 t 0
    trial "$mode" failed '0|1' 3 t 0
    trial "$mode" failed '0|0' 3 t 0
    trial "$mode" failed '1|0' 0 t 0
    trial "$mode" failed '1|1' 0 t 0
    trial "$mode" failed '0|2' 0 t 0
    trial "$mode" failed 'unexpected' 0 t 0
    trial "$mode" failed $'0|1\n0|0' 0 t 0
done
trial apply failed '0|0' 0 t 0
trial verify ok '0|0' 0 f 0
trial verify ok '0|1' 0 t 0
trial verify failed '0|1' 0 t 3
trial verify failed '0|1' 0 f 3
trial verify failed '0|1' 0 f 0
trial verify failed '0|1' 0 '' 0
trial verify failed '0|1' 0 'unexpected' 0
trial verify failed '0|1' 0 $'t\nf' 0
[[ $trials == 27 ]]
for mode in apply verify rollback; do
    for invalid in '0|1|0|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' '0|0|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' '1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' \
        '0|1|1|2|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' '0|1|2|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|131' '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|1|132' '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|133' \
        '0|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|131' '0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|129' $'0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132\nextra' \
        $'0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|128\n0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|128'; do
        trial "$mode" failed "$invalid" 0 t 0
    done
    trial "$mode" failed '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' 3 t 0
    trial "$mode" failed '0|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|131' 3 t 0
done
trial apply failed '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' 0 t 0
mock_info_rc=3 trial apply failed '0|1' 0 t 0
mock_info=$'130|3|1|1|1|1|1|1|1|1|1\nextra' trial apply failed '0|1' 0 t 0
trial rollback failed '0|1' 0 t 0
trial rollback failed '0|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|131' 0 t 0
trial rollback failed '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' 0 t 0
for history in '0|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|131' '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132'; do
    trial verify ok "$history" 0 t 0
    trial verify failed "$history" 0 t 3
    trial verify failed "$history" 0 f 0
    mock_visit_rc=3 trial verify failed "$history" 0 t 0
    for bad in f '' 'unexpected' $'t\nf'; do
        mock_visit="$bad" trial verify failed "$history" 0 t 0
    done
done
mock_permission_rc=3 trial verify failed '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' 0 t 0
for bad in f '' 'unexpected' $'t\nf'; do
    mock_permission="$bad" trial verify failed '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132' 0 t 0
done
for history in '0|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|133' '0|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|134' '0|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|135' \
    '0|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|136' '0|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|137' \
    '0|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|138'; do
    trial verify ok "$history" 0 t 0
    trial rollback failed "$history" 0 t 0
    mock_property_rc=3 trial verify failed "$history" 0 t 0
    for bad in f '' 'unexpected' $'t\nf'; do
        mock_property="$bad" trial verify failed "$history" 0 t 0
    done
done
for mode in apply verify rollback; do
    for invalid in '0|1|1|1|0|1|0|0|0|0|0|0|0|0|0|0|0|0|134' '0|1|1|1|1|1|1|0|1|0|0|0|0|0|0|0|0|0|137' '0|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|138' \
        '0|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|1|137' '1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|137' '0|0|0|0|0|0|0|0|1|0|0|0|0|0|0|0|0|0|137' \
        '0|1|1|1|2|1|1|1|1|0|0|0|0|0|0|0|0|0|137' '0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|137' \
        '0|1|1|1|1|1|1|1|0|1|0|0|0|0|0|0|0|0|138' '0|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|139' '0|1|1|1|1|1|1|1|1|2|0|0|0|0|0|0|0|0|138' \
        '0|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|1|138' '0|0|0|0|0|0|0|0|0|1|0|0|0|0|0|0|0|0|138'; do
        trial "$mode" failed "$invalid" 0 t 0
    done
done
for history in '0|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|139' \
    '0|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|140' \
    '0|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|141' \
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|142' \
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|143' \
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|144' \
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|145'; do
    trial verify ok "$history" 0 t 0
    trial rollback failed "$history" 0 t 0
    mock_import_rc=3 trial verify failed "$history" 0 t 0
    mock_property=f trial verify failed "$history" 0 t 0
    for bad in f '' 'unexpected' $'t\nf'; do
        mock_import="$bad" trial verify failed "$history" 0 t 0
    done
done
for mode in apply verify rollback; do
    for invalid in '0|1|1|1|1|1|1|1|1|1|1|0|1|0|0|0|0|0|141' \
        '0|1|1|1|1|1|1|1|1|1|0|1|1|1|1|0|0|0|143' \
        '0|1|1|1|1|1|1|1|1|1|1|1|1|1|0|1|1|0|145' \
        '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|145' \
        '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|144' \
        '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|145' \
        '0|1|1|1|1|1|1|1|1|1|1|1|1|2|1|1|1|0|145' \
        '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|146' \
        '1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|145' \
        '0|1|1|1|1|1|1|1|1|0|1|1|1|1|1|1|1|0|145' \
        '0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|1|0|145' \
        '0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|145'; do
        trial "$mode" failed "$invalid" 0 t 0
    done
done
history="0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|146"
trial verify ok "$history" 0 t 0
mock_edit_rc=3 trial verify failed "$history" 0 t 0
for bad in f '' 'unexpected' $'t\nf'; do
    mock_edit="$bad" trial verify failed "$history" 0 t 0
done
for mode in apply verify rollback; do
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|1|0|146" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|2|0|146" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|147" 0 t 0
done
history="0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|147"
trial verify ok "$history" 0 t 0
mock_period_rc=3 trial verify failed "$history" 0 t 0
for bad in f '' 'unexpected' $'t\nf'; do
    mock_period="$bad" trial verify failed "$history" 0 t 0
done
for mode in apply verify rollback; do
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|2|0|147" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|147" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|148" 0 t 0
done
history="0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|148"
trial verify ok "$history" 0 t 0
mock_count_rc=3 trial verify failed "$history" 0 t 0
for bad in f '' 'unexpected' $'t\nf'; do
    mock_count="$bad" trial verify failed "$history" 0 t 0
done
for mode in apply verify rollback; do
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|1|0|148" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|2|0|148" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|148" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|149" 0 t 0
    trial "$mode" failed "$history" 3 t 0
done
history="0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|149"
trial verify ok "$history" 0 t 0
trial rollback failed "$history" 0 t 0
mock_service_end_rc=3 trial verify failed "$history" 0 t 0
mock_count=f trial verify failed "$history" 0 t 0
mock_period=f trial verify failed "$history" 0 t 0
for bad in f '' 'unexpected' $'t\nf'; do
    mock_service_end="$bad" trial verify failed "$history" 0 t 0
done
# Gaps, duplicate rows, a failed or mismatched script, and an unknown newer version.
for mode in apply verify rollback; do
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|1|0|149" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|2|1|0|149" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|2|0|149" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|149" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|149" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|150" 0 t 0
    trial "$mode" failed "$history" 3 t 0
done
base="$history"
add_version() {
    local number=$1 steps=$2 rollback=$3 step
    printf -- '-- split-migration: V%s__isolated_case.sql\n-- split-steps: %s\n-- split-rollback: %s\nSELECT 1;\n' \
        "$number" "$steps" "$rollback" > "$workdir/verify-v$number.sql"
    for step in $steps; do
        [[ "$step" == none ]] || printf -- '-- step of added %s %s\nSELECT 1;\n' "$step" "$number" > "$workdir/$step-v$number.sql"
    done
}
plan() {
    trials=$((trials + 1))
    local expected=$1 actual=ok
    shift
    bash "$workdir/split-apply.sh" plan "$@" >/dev/null 2>&1 || actual=failed
    if [[ "$actual" != "$expected" ]]; then
        echo "Unexpected plan result for $*" >&2
        exit 1
    fi
}
plan ok 149
plan failed 150
plan failed
add_version 150 none none
add_version 152 'apply build' yes
add_version 1000 'backfill reconcile' yes
plan ok 1000
plan failed 152
v150='150:V150__isolated_case.sql' v152='152:V152__isolated_case.sql' v1000='1000:V1000__isolated_case.sql'
for mock_added in "$v150" "$v150,$v152" "$v150,$v152,$v1000"; do
    trial verify ok "$base" 0 t 0
    trial rollback failed "$base" 0 t 0
    mock_service_end=f trial verify failed "$base" 0 t 0
    mock_added_bad=150 trial verify failed "$base" 0 t 0
done
mock_added_bad=1000 trial verify failed "$base" 0 t 0
for mode in apply verify rollback; do
    for mock_added in "$v152" "$v1000" "$v150,$v1000" "$v152,$v150" "$v150,$v150" "$v150,$v152,$v152" \
        "150:V150__another_name.sql" "150:" "$v150,151:V151__isolated_case.sql" "$v150,$v152,$v1000,1001:V1001__x.sql" \
        "$v150," "unexpected"; do
        trial "$mode" failed "$base" 0 t 0
    done
    mock_added="$v150"
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|148" 0 t 0
    trial "$mode" failed "0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|149" 0 t 0
    trial "$mode" failed "$base" 3 t 0
done
broken() {
    local mode
    plan failed 1000
    for mode in apply verify; do
        mock_added="$v150,$v152,$v1000" trial "$mode" failed "$base" 0 t 0
    done
    add_version 150 none none
    add_version 152 'apply build' yes
}
mv "$workdir/apply-v152.sql" "$workdir/kept"; broken; rm "$workdir/kept"
: > "$workdir/build-v152.sql"; broken
mv "$workdir/verify-v152.sql" "$workdir/kept"; broken; rm "$workdir/kept"
sed -i 1d "$workdir/verify-v152.sql"; broken
sed -i 2d "$workdir/verify-v152.sql"; broken
sed -i 3d "$workdir/verify-v152.sql"; broken
sed -i '1s/V152/V151/' "$workdir/verify-v152.sql"; broken
sed -i '2s/apply build/apply/' "$workdir/verify-v152.sql"; broken
sed -i '2s/apply build/apply build apply/' "$workdir/verify-v152.sql"; broken
sed -i '2s/apply build/apply build grant/' "$workdir/verify-v152.sql"; broken
sed -i '3s/yes/later/' "$workdir/verify-v152.sql"; broken
touch "$workdir/reconcile-v150.sql"; broken; rm "$workdir/reconcile-v150.sql"
touch "$workdir/rollback-v150.sql"; broken; rm "$workdir/rollback-v150.sql"
touch "$workdir/verify-v152-index.sql"; broken; rm "$workdir/verify-v152-index.sql"
touch "$workdir/grant-v152.sql"; broken; rm "$workdir/grant-v152.sql"
for unused in 155 164; do add_version "$unused" none none; broken; rm "$workdir/verify-v$unused.sql"; done
plan ok 1000

psql() {
    local statement
    IFS= read -r -d '' statement || :
    case "$statement" in
        *'-- step of added '*)
            statement=${statement#*'-- step of added '}
            echo "${statement%%$'\n'*}" >> "$mock_steps"
            [[ "$* " == *"SET lock_timeout = '3s' "* ]] || return 3
            [[ "${statement%%$'\n'*}" != "$mock_failing" ]] || return 3 ;;
        *'-- split-migration: V'*) echo t ;;
        *'max(version::int)'*) echo "$mock_info" ;;
        *"version = '129'"*) echo "$mock_history" ;;
        '') echo "sairo-split-grants-through=$mock_marker" ;;
        *) echo t ;;
    esac
}
export -f psql
export mock_marker=152 mock_history="$base|$v150,$v152" mock_info='152|3|1|1|1|1|1|1|1|1|1'
export mock_failing='build 152'
if output=$(bash "$workdir/split-apply.sh" apply 2>&1 </dev/null) || [[ "$output" == *'grants applied'* ]]; then
    echo "A failed added step was reported as applied: $output" >&2
    exit 1
fi
[[ "$(cat "$mock_steps")" == $'apply 152\nbuild 152' ]]
: > "$mock_steps"
export mock_failing=''
if ! output=$(bash "$workdir/split-apply.sh" apply 2>&1 </dev/null) || [[ "$output" != *'grants applied through V152'* ]]; then
    echo "The added grant scripts were not applied: $output" >&2
    exit 1
fi
[[ "$(cat "$mock_steps")" == $'apply 152\nbuild 152' ]]
rm "$workdir"/*-v150.sql "$workdir"/*-v152.sql "$workdir"/*-v1000.sql
every='' listed=''
for number in 150 151 152 153 154 156 157 159 160 162 163 165 166 167; do
    add_version "$number" 'apply build' yes
    every+="apply $number"$'\n'"build $number"$'\n'
    listed+="${listed:+,}$number:V${number}__isolated_case.sql"
done
plan ok 167
plan failed 166
[[ "$(bash "$workdir/split-apply.sh" plan 167 | grep -c ' apply build$')" == 14 ]]
export mock_marker=167 mock_history="$base|$listed" mock_info='167|3|1|1|1|1|1|1|1|1|1'
for failing in 'apply 150' 'build 166' 'apply 167'; do
    : > "$mock_steps"
    if mock_failing="$failing" bash "$workdir/split-apply.sh" apply >/dev/null 2>&1 </dev/null; then
        echo "An interrupted grant step was reported as applied: $failing" >&2
        exit 1
    fi
    [[ "$(tail -n 1 "$mock_steps")" == "$failing" ]]
    : > "$mock_steps"
    output=$(bash "$workdir/split-apply.sh" apply 2>&1 </dev/null)
    [[ "$output" == *'grants applied through V167'* && "$(cat "$mock_steps")" == "${every%$'\n'}" ]]
done
echo "SPLIT_PASS migration history and grant verification fail closed ($trials checks)"
