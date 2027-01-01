#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.." && pwd)
deploy_script="$root/deploy/deploy.sh"
compose_file="$root/deploy/db-runtime/compose.smoke.yml"
project="sairo-work-hold-$$"
compose=(docker --context default compose -p "$project" -f "$compose_file")
trap '"${compose[@]}" down --volumes --remove-orphans >/dev/null 2>&1' EXIT
as_role() {
    local role=$1 password=$2
    shift 2
    docker --context default compose -p "$project" -f "$compose_file" exec -T -e PGPASSWORD="$password" db psql \
        -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -d boundary_test -U "$role" "$@"
}
"${compose[@]}" up -d --wait db
as_role boundary_admin isolated-admin <<'SQL'
CREATE ROLE boundary_hold_owner NOLOGIN;
GRANT boundary_hold_owner TO boundary_migrator;
ALTER ROLE boundary_migrator SET role = 'boundary_hold_owner';
GRANT USAGE ON SCHEMA public TO boundary_hold_owner;
CREATE TABLE public.shedlock (name varchar(64) PRIMARY KEY, lock_until timestamp NOT NULL, locked_at timestamp NOT NULL, locked_by varchar(255) NOT NULL);
CREATE TABLE public.import_batch (id bigint, status text, updated_at timestamptz);
CREATE TABLE public.import_row_result (batch_id bigint, updated_at timestamptz);
CREATE TABLE public.billing_invoice (status text);
CREATE TABLE public.billing_charge_attempt (result text, attempted_at timestamptz);
CREATE TABLE public.refund_request (status text, pg_requested_at timestamptz);
CREATE TABLE public.system_job_run (job_name text, status text, started_at timestamptz);
CREATE TABLE public.export_job (status text, created_at timestamptz);
ALTER TABLE public.export_job OWNER TO boundary_hold_owner;
ALTER TABLE public.shedlock OWNER TO boundary_hold_owner;
ALTER TABLE public.import_batch OWNER TO boundary_hold_owner;
ALTER TABLE public.import_row_result OWNER TO boundary_hold_owner;
ALTER TABLE public.billing_invoice OWNER TO boundary_hold_owner;
ALTER TABLE public.billing_charge_attempt OWNER TO boundary_hold_owner;
ALTER TABLE public.refund_request OWNER TO boundary_hold_owner;
ALTER TABLE public.system_job_run OWNER TO boundary_hold_owner;
GRANT USAGE ON SCHEMA public TO sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON public.shedlock, public.refund_request TO sairo_operator_runtime;
SQL
start_job="SET lock_timeout = '2s'; INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by)
    VALUES ('hold-probe', timezone('utc', now()) + interval '1 minute', timezone('utc', now()), 'hold-host')"

for name in sending_payments work_query running_work longer_wait port_can_stop stop_without_new_jobs billing_cycle_state \
    payment_switch_ready wait_for_connections wait_for_exports connection_limits_allow; do
    definition=$(sed -n "/^${name}() {\$/,/^}\$/p" "$deploy_script" | tr -d '\r')
    [[ -n $definition ]]
    eval "$definition"
done
DB_MIGRATOR_USERNAME=boundary_migrator
SPLIT_MIGRATOR_PASSWORD=isolated-migrator
db_split_query() { as_role "$1" "$2" -f -; }
OPEN_TRANSACTION_SECONDS=3
NGINX_UNCERTAIN=false
WAIT_QUERY_LIMIT_SECONDS=30
PAYMENT_SWITCH_WAIT_SECONDS=0
CONNECTION_WAIT_SECONDS=0
EXPORT_WAIT_SECONDS=0
IDLE_WORK="imports:0;locks:0;charges:0"
stops=0
blocked=0
stop_service() {
    stops=$((stops + 1))
    if ! as_role sairo_operator_runtime isolated-operator -c "$start_job" 2>/dev/null; then
        blocked=$((blocked + 1))
    fi
    for table in import_batch billing_charge_attempt refund_request system_job_run; do
        if ! as_role boundary_migrator isolated-migrator 2>/dev/null \
            -c "SET lock_timeout = '1s'; BEGIN; LOCK TABLE public.$table IN ROW EXCLUSIVE MODE; ROLLBACK"; then
            blocked=$((blocked + 1))
        fi
        as_role boundary_migrator isolated-migrator -c "SELECT count(*) FROM public.$table" >/dev/null
    done
}

[[ $(as_role boundary_migrator isolated-migrator -c "SELECT current_user || ':' || session_user") == "boundary_hold_owner:boundary_migrator" ]]
[[ $(running_work "'hold-host'") == "$IDLE_WORK" ]]
stop_without_new_jobs held-service "'hold-host'"
[[ $stops == 1 && $blocked == 5 ]]
fixed=$(declare -f stop_without_new_jobs)
mutated=${fixed/"NOT IN (session_user, 'rdsadmin')"/"NOT IN (current_user, 'rdsadmin')"}
[[ $mutated != "$fixed" ]]
eval "$mutated"
for attempt in 1 2; do
    outcome=0
    stop_without_new_jobs own-session "'hold-host'" || outcome=$?
    [[ $outcome == 1 && $stops == 1 ]]
done
eval "$fixed"
stop_without_new_jobs held-again "'hold-host'"
[[ $stops == 2 && $blocked == 10 ]]
stops=1
normal=$(declare -f stop_service)
stop_service() {
    as_role boundary_admin isolated-admin -c "SELECT pg_terminate_backend(pid) FROM pg_locks
        WHERE relation = 'public.shedlock'::regclass AND mode = 'ShareRowExclusiveLock' AND granted" >/dev/null
}
outcome=0
stop_without_new_jobs lost-hold "'hold-host'" || outcome=$?
[[ $outcome == 3 ]]
eval "$normal"
echo "STOP_REPRODUCED the former comparison counts its own session and never stops an instance"
as_role sairo_operator_runtime isolated-operator -c "$start_job"
outcome=0
stop_without_new_jobs busy-service "'hold-host'" || outcome=$?
[[ $outcome == 1 && $stops == 1 ]]
[[ $(as_role boundary_migrator isolated-migrator -c "WITH gone AS (DELETE FROM public.shedlock WHERE name = 'hold-probe' RETURNING 1) SELECT count(*) FROM gone") == 1 ]]
as_role boundary_migrator isolated-migrator -c "BEGIN" \
    -c "LOCK TABLE public.import_row_result IN ACCESS EXCLUSIVE MODE" -c "SELECT pg_sleep(60)" -c "COMMIT" >/dev/null &
locker=$!
sleep 4
started=$SECONDS
outcome=0
stop_without_new_jobs blocked-read "'hold-host'" || outcome=$?
waited=$((SECONDS - started))
[[ $outcome == 1 && $stops == 1 ]]
(( waited >= 28 && waited < 42 ))
[[ $(as_role boundary_migrator isolated-migrator -c "SELECT count(*) FROM pg_locks
    WHERE relation = 'public.shedlock'::regclass AND mode = 'ShareRowExclusiveLock'") == 0 ]]
kill -0 "$locker"
echo "HOLD_RELEASED a blocked read gave the job tables back after ${waited}s"
wait "$locker"
as_role boundary_migrator isolated-migrator -c "INSERT INTO public.system_job_run
    VALUES ('import-support-payment', 'SUCCESS', now()), ('other-job', 'RUNNING', now()),
           ('import-support-payment', 'RUNNING', now() - interval '3 hours')"
[[ $(running_work "'hold-host'") == "$IDLE_WORK" ]]
as_role boundary_migrator isolated-migrator \
    -c "INSERT INTO public.system_job_run VALUES ('import-support-payment', 'RUNNING', now() - interval '65 minutes')"
[[ $(running_work "'hold-host'") == "imports:0;locks:0;charges:1" ]]
outcome=0
stop_without_new_jobs paying-service "'hold-host'" || outcome=$?
[[ $outcome == 1 && $stops == 1 ]]
as_role boundary_migrator isolated-migrator -c "DELETE FROM public.system_job_run"
payment_switch_ready
expect_sending() {
    if payment_switch_ready; then
        echo "a payment being sent did not stop the switch: $1" >&2
        exit 1
    fi
    [[ $(running_work "'hold-host'") == "imports:0;locks:0;charges:1" ]]
    outcome=0
    stop_without_new_jobs paying-service "'hold-host'" || outcome=$?
    [[ $outcome == 1 && $stops == 1 ]]
}
expect_settled() {
    payment_switch_ready
    [[ $(running_work "'hold-host'") == "$IDLE_WORK" ]]
}
change() { as_role boundary_migrator isolated-migrator -c "$1"; }
change "INSERT INTO public.billing_charge_attempt VALUES ('PROCESSING', now() - interval '4 minutes')"
expect_sending 'charge attempt just recorded'
change "UPDATE public.billing_charge_attempt SET attempted_at = now() - interval '6 minutes'"
expect_settled
change "UPDATE public.billing_charge_attempt SET result = 'VERIFYING', attempted_at = now()"
expect_settled
change "INSERT INTO public.billing_invoice VALUES ('VERIFYING'), ('PROCESSING')"
expect_settled
change "INSERT INTO public.refund_request VALUES ('VERIFYING', now())"
expect_settled
change "INSERT INTO public.refund_request VALUES ('PROCESSING', now() - interval '4 minutes')"
expect_sending 'refund just requested'
change "UPDATE public.refund_request SET pg_requested_at = now() - interval '3 hours'"
expect_settled
change "DELETE FROM public.refund_request; DELETE FROM public.billing_invoice; DELETE FROM public.billing_charge_attempt"
docker --context default compose -p "$project" -f "$compose_file" exec -T -e PGPASSWORD=isolated-operator \
    -e PGAPPNAME=sairo-payment-send-lock db psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -d boundary_test \
    -U sairo_operator_runtime -c "SELECT pg_advisory_lock_shared(4242)" -c "SELECT pg_sleep(45)" >/dev/null &
sender=$!
sleep 4
expect_sending 'payment send lock held by another role'
wait "$sender"
expect_settled
as_role sairo_operator_runtime isolated-operator -c "SELECT pg_advisory_lock_shared(4242)" -c "SELECT pg_sleep(8)" >/dev/null &
sender=$!
sleep 3
expect_settled
wait "$sender"

wait_for_exports
change "INSERT INTO public.export_job VALUES ('COMPLETED', now()), ('FAILED', now())"
wait_for_exports
change "INSERT INTO public.export_job VALUES ('PENDING', now() - interval '3 minutes')"
if wait_for_exports; then exit 1; fi
change "DROP TABLE public.export_job"
if wait_for_exports; then exit 1; fi

as_role boundary_admin isolated-admin -c "ALTER ROLE sairo_operator_runtime CONNECTION LIMIT 3"
wait_for_connections sairo_operator_runtime 3
as_role sairo_operator_runtime isolated-operator -c "SELECT pg_sleep(12)" >/dev/null &
sender=$!
sleep 3
wait_for_connections sairo_operator_runtime 2
if wait_for_connections sairo_operator_runtime 3; then exit 1; fi
wait "$sender"
as_role boundary_admin isolated-admin -c "ALTER ROLE sairo_operator_runtime CONNECTION LIMIT -1"
wait_for_connections sairo_operator_runtime 4
if wait_for_connections sairo_missing_runtime 1; then exit 1; fi
[[ $(billing_cycle_state) == "billing-cycle:idle" ]]
for sample in "10 minutes|20 minutes|billing-cycle:running:1200" "31 minutes|-1 minutes|billing-cycle:overrun" \
    "10 minutes|-9 minutes|billing-cycle:idle" "180 minutes|-150 minutes|billing-cycle:idle"; do
    IFS='|' read -r started remaining expected <<<"$sample"
    as_role boundary_migrator isolated-migrator -c "INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by)
        VALUES ('billing-cycle', timezone('utc', now()) + interval '$remaining', timezone('utc', now()) - interval '$started', 'old-host')"
    state=$(billing_cycle_state)
    [[ $state == "$expected" || ( $expected == *:running:* && $state =~ ^billing-cycle:running:1[12][0-9][0-9]$ ) ]]
    locks=1
    if [[ $expected == *:idle ]]; then locks=0; fi
    [[ $(running_work "'old-host'") == "imports:0;locks:$locks;charges:0" ]]
    [[ $(running_work "'hold-host'") == "imports:0;locks:0;charges:0" ]]
    if [[ $expected == *:overrun ]]; then
        outcome=0
        stop_without_new_jobs overrun-billing "'old-host'" || outcome=$?
        [[ $outcome == 1 && $stops == 1 ]]
    fi
    as_role boundary_migrator isolated-migrator -c "DELETE FROM public.shedlock WHERE name = 'billing-cycle'"
done
for statement in "SELECT 1" "LOCK TABLE public.refund_request IN ROW EXCLUSIVE MODE"; do
    as_role sairo_operator_runtime isolated-operator \
        -c "BEGIN" -c "$statement" -c "SELECT pg_sleep(12)" -c "COMMIT" >/dev/null &
    transaction=$!
    sleep 4
    outcome=0
    stop_without_new_jobs open-transaction "'hold-host'" || outcome=$?
    [[ $outcome == 1 && $stops == 1 ]]
    wait "$transaction"
    stops=0
    blocked=0
    stop_without_new_jobs after-transaction "'hold-host'"
    [[ $stops == 1 && $blocked == 5 ]]
    as_role boundary_migrator isolated-migrator -c "DELETE FROM public.shedlock WHERE name = 'hold-probe'"
done
definition=$(sed -n "/^psql_as() {\$/,/^}\$/p" "$root/deploy/db-runtime/split-apply.sh")
[[ -n $definition ]]
eval "$definition"
psql() {
    "${compose[@]}" exec -T -e PGPASSWORD="$PGPASSWORD" db psql -h 127.0.0.1 -d boundary_test -U "$PGUSER" "$@"
}
export SAIRO_PSQL=local
as_role boundary_migrator isolated-migrator \
    -c "BEGIN" -c "LOCK TABLE public.refund_request IN ACCESS SHARE MODE" -c "SELECT pg_sleep(15)" -c "COMMIT" >/dev/null &
reader=$!
sleep 4
started=$SECONDS
if answer=$(psql_as boundary_migrator isolated-migrator 2>&1 <<<"GRANT SELECT ON public.refund_request TO sairo_member_runtime; ALTER TABLE public.refund_request ADD COLUMN probe int;"); then
    echo "a grant step waited behind a reader" >&2
    exit 1
fi
[[ $answer == *"lock timeout"* ]]
(( SECONDS - started < 9 ))
wait "$reader"
[[ $(psql_as boundary_migrator isolated-migrator <<<"SHOW lock_timeout") == 3s ]]
[[ $(psql_as boundary_migrator isolated-migrator -v covered=149 <<<"SELECT :covered") == 149 ]]
MEMBER_PAIR_CONNECTIONS=$(sed -n 's/^MEMBER_PAIR_CONNECTIONS=//p' "$deploy_script")
OPERATOR_PAIR_CONNECTIONS=$(sed -n 's/^OPERATOR_PAIR_CONNECTIONS=//p' "$deploy_script")
for limits in "35 25 yes" "30 20 yes" "-1 -1 yes" "25 25 no" "35 10 no" "0 20 no"; do
    read -r member operator allowed <<<"$limits"
    as_role boundary_admin isolated-admin -c "ALTER ROLE sairo_member_runtime CONNECTION LIMIT $member" \
        -c "ALTER ROLE sairo_operator_runtime CONNECTION LIMIT $operator"
    answer=no
    if connection_limits_allow 2>/dev/null; then answer=yes; fi
    [[ $answer == "$allowed" ]]
done
echo "JOB_HOLD_PASS no job, import, charge or refund can start while an instance is being stopped"
