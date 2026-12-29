#!/usr/bin/env bash
set -euo pipefail

deploy_script=$1
project=$2
compose_file=$3
as_role() {
    local role=$1 password=$2
    shift 2
    docker --context default compose -p "$project" -f "$compose_file" exec -T -e PGPASSWORD="$password" db psql \
        -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -d boundary_test -U "$role" "$@"
}
start_job="SET lock_timeout = '2s'; INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by)
    VALUES ('hold-probe', timezone('utc', now()) + interval '1 minute', timezone('utc', now()), 'hold-host')"

for name in work_query running_work stop_without_new_jobs; do
    definition=$(sed -n "/^${name}() {\$/,/^}\$/p" "$deploy_script" | tr -d '\r')
    [[ -n $definition ]]
    eval "$definition"
done
DB_MIGRATOR_USERNAME=boundary_migrator
SPLIT_MIGRATOR_PASSWORD=isolated-migrator
db_split_query() { as_role "$1" "$2" -f -; }
IDLE_WORK="imports:0;locks:0;charges:0"
stops=0
blocked=0
stop_service() {
    stops=$((stops + 1))
    if ! as_role sairo_operator_runtime isolated-operator -c "$start_job" 2>/dev/null; then
        blocked=$((blocked + 1))
    fi
    for table in import_batch billing_charge_attempt refund_request; do
        if ! as_role boundary_migrator isolated-migrator 2>/dev/null \
            -c "SET lock_timeout = '1s'; BEGIN; LOCK TABLE public.$table IN ROW EXCLUSIVE MODE; ROLLBACK"; then
            blocked=$((blocked + 1))
        fi
        as_role boundary_migrator isolated-migrator -c "SELECT count(*) FROM public.$table" >/dev/null
    done
}

[[ $(running_work "'hold-host'") == "$IDLE_WORK" ]]
stop_without_new_jobs held-service "'hold-host'"
[[ $stops == 1 && $blocked == 4 ]]
as_role sairo_operator_runtime isolated-operator -c "$start_job"
outcome=0
stop_without_new_jobs busy-service "'hold-host'" || outcome=$?
[[ $outcome == 1 && $stops == 1 ]]
[[ $(as_role boundary_migrator isolated-migrator -c "WITH gone AS (DELETE FROM public.shedlock WHERE name = 'hold-probe' RETURNING 1) SELECT count(*) FROM gone") == 1 ]]
echo "JOB_HOLD_PASS no job, import, charge or refund can start while an instance is being stopped"
