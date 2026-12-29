#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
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
CREATE TABLE public.billing_charge_attempt (result text, attempted_at timestamptz);
CREATE TABLE public.refund_request (status text, pg_requested_at timestamptz);
CREATE TABLE public.notification_delivery (status text);
ALTER TABLE public.notification_delivery OWNER TO boundary_hold_owner;
ALTER TABLE public.shedlock OWNER TO boundary_hold_owner;
ALTER TABLE public.import_batch OWNER TO boundary_hold_owner;
ALTER TABLE public.import_row_result OWNER TO boundary_hold_owner;
ALTER TABLE public.billing_charge_attempt OWNER TO boundary_hold_owner;
ALTER TABLE public.refund_request OWNER TO boundary_hold_owner;
GRANT USAGE ON SCHEMA public TO sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON public.shedlock, public.refund_request TO sairo_operator_runtime;
SQL
start_job="SET lock_timeout = '2s'; INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by)
    VALUES ('hold-probe', timezone('utc', now()) + interval '1 minute', timezone('utc', now()), 'hold-host')"

eval "$(sed -n '/^work_query() {$/,/^}$/p' "$deploy_script" | tr -d '\r')"
DB_MIGRATOR_USERNAME=boundary_migrator
SPLIT_MIGRATOR_PASSWORD=isolated-migrator
source "$root/tmp/functions.sh"
db_split_query() { as_role "$1" "$2" -f -; }
batch=false; port=8082; service=api-ops; old_id=old; old_host=hold-host
state=true; stops=0; blocked=0; LOSE_HOLD=false
calls=$(mktemp)
connections() { echo 0; }
live_route() { true; }
compose_id() { echo old; }
require_change_window() { true; }
quick() { "$@"; }
timeout() { while [[ $1 == -* || $1 == *s ]]; do [[ $1 == -k ]] && shift; shift; done; "$@"; }
docker() {
    case "$1" in
        --context) command docker "$@" ;;
        inspect) cat "$calls.state" ;;
        stop)
            echo stop >> "$calls"
            if [ "$LOSE_HOLD" = true ]; then
                as_role boundary_admin isolated-admin -c "SELECT pg_terminate_backend(pid) FROM pg_locks WHERE mode = 'ShareRowExclusiveLock' AND relation = 'public.shedlock'::regclass" >/dev/null
            elif ! as_role sairo_operator_runtime isolated-operator -c "$start_job" 2>/dev/null; then
                echo blocked >> "$calls"
            fi
            echo "false false ${EXIT_CODE:-143}" > "$calls.state" ;;
    esac
}
reset() { : > "$calls"; echo true > "$calls.state"; }
clear_jobs() { as_role boundary_migrator isolated-migrator -c "DELETE FROM public.shedlock"; }
reset; retire; [[ $(paste -sd, "$calls") == stop,blocked ]]; echo "PASS stops once while jobs are held out"
reset; retire; [[ $(paste -sd, "$calls") == stop,blocked ]]; echo "PASS works for the second instance"
reset; as_role sairo_operator_runtime isolated-operator -c "$start_job"; outcome=0; TRIES=2 retire || outcome=$?
[[ $outcome == 1 && ! -s $calls ]]; clear_jobs; echo "PASS a running job is left alone"
for row in "import_batch (id, status, updated_at) VALUES (1, 'EXECUTING', now() - interval '3 hours')" "billing_charge_attempt VALUES ('PROCESSING', now() - interval '3 hours')" "refund_request VALUES ('PROCESSING', now() - interval '3 hours')"; do
    as_role boundary_migrator isolated-migrator -c "INSERT INTO public.$row"
    reset; outcome=0; TRIES=1 retire || outcome=$?; [[ $outcome == 1 && ! -s $calls ]]
    as_role boundary_migrator isolated-migrator -c "DELETE FROM public.${row%% *}"
done
echo "PASS old unresolved work is left alone"
as_role sairo_operator_runtime isolated-operator -c "BEGIN" -c "SELECT 1" -c "SELECT pg_sleep(14)" -c "COMMIT" >/dev/null &
sleep 2; reset; outcome=0; TRIES=1 retire || outcome=$?; [[ $outcome == 1 && ! -s $calls ]]; wait $!
echo "PASS an open transaction is left alone"
reset; LOSE_HOLD=true; outcome=0; retire || outcome=$?; LOSE_HOLD=false
[[ $outcome == 2 && $(paste -sd, "$calls") == stop ]]; echo "PASS a lost hold stops the procedure"
reset; retire; [[ $(paste -sd, "$calls") == stop,blocked ]]; echo "PASS works again afterwards"
clear_jobs
as_role boundary_migrator isolated-migrator -c "INSERT INTO public.shedlock VALUES ('notification-delivery-retry', timezone('utc', now()) - interval '1 minute', timezone('utc', now()) - interval '11 minutes', 'hold-host')"
reset; outcome=0; TRIES=1 retire || outcome=$?; [[ $outcome == 1 && ! -s $calls ]]; clear_jobs; echo "PASS an overrun job is left alone"
as_role boundary_migrator isolated-migrator -c "INSERT INTO public.shedlock VALUES ('billing-cycle', timezone('utc', now()) - interval '1 minute', timezone('utc', now()) - interval '2 minutes', 'hold-host')"
reset; retire; [[ $(paste -sd, "$calls") == stop,blocked ]]; clear_jobs; echo "PASS a finished job does not block"
reset; outcome=0; EXIT_CODE=137 retire || outcome=$?; [[ $outcome == 2 ]]; echo "PASS a killed container stops the procedure"
batch=true
finished_job() { as_role boundary_migrator isolated-migrator -c "INSERT INTO public.shedlock VALUES ('export-job-generate', timezone('utc', now()) - interval '$1 seconds' + interval '5 seconds', timezone('utc', now()) - interval '$1 seconds', 'hold-host')"; }
clear_jobs; finished_job 20; reset; retire; [[ $(paste -sd, "$calls") == stop,blocked ]]; echo "PASS a freshly returned job thread allows the stop"
clear_jobs; finished_job 200; reset; outcome=0; TRIES=1 retire || outcome=$?; [[ $outcome == 1 && ! -s $calls ]]; echo "PASS a silent job thread is left alone"
clear_jobs; reset; outcome=0; TRIES=1 retire || outcome=$?; [[ $outcome == 1 && ! -s $calls ]]; echo "PASS an unknown job thread is left alone"
batch=false; as_role boundary_migrator isolated-migrator -c "INSERT INTO public.notification_delivery VALUES ('PENDING')"
reset; outcome=0; TRIES=1 retire || outcome=$?; [[ $outcome == 1 && ! -s $calls ]]; echo "PASS a pending notification is left alone"
