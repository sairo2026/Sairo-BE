#!/usr/bin/env bash
# Exercise failure handling without a database. Fail if apply gets as far as writing grants.
set -euo pipefail
workdir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
export PGHOST=invalid.invalid PGDATABASE=boundary_test SAIRO_PSQL=local
export SAIRO_DB_MIGRATOR_USER=isolated SAIRO_DB_MIGRATOR_PASSWORD=isolated
psql() {
    local statement
    statement=$(cat)
    case "$statement" in
        *'max(version::int)'*) echo '130|3|1|1|1|1|1|1|1|1|1' ;;
        *"version = '129'"*) echo "$mock_history"; return "$mock_history_rc" ;;
        *'internal_test_office_application'*) echo "$mock_acl"; return "$mock_acl_rc" ;;
        *'runtime'*|*'role'*)
            if [[ "$mock_mode" == apply ]]; then echo UNEXPECTED_SQL >&2; return 9; fi
            echo t ;;
        *) echo UNEXPECTED_SQL >&2; return 9 ;;
    esac
}
export -f psql
export mock_mode mock_history mock_history_rc mock_acl mock_acl_rc
trial() {
    local expected=$2 output actual
    mock_mode=$1 mock_history=$3 mock_history_rc=$4 mock_acl=$5 mock_acl_rc=$6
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
echo 'SPLIT_PASS migration history and grant verification fail closed'
