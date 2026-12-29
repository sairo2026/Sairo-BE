IDLE_WORK="imports:0;locks:0;charges:0"
JOBS_DONE="overrun:0;sending:0;thread:ok"
unresolved_sql() {
    cat <<SQL
SELECT 'open:' || (SELECT count(*) FROM public.import_batch WHERE status = 'EXECUTING')
     + (SELECT count(*) FROM public.billing_charge_attempt WHERE result = 'PROCESSING')
     + (SELECT count(*) FROM public.refund_request WHERE status = 'PROCESSING');
SELECT 'overrun:' || count(*)
     || ';sending:' || (SELECT count(*) FROM public.notification_delivery WHERE status = 'PENDING')
     || ';thread:' || CASE
          WHEN '$batch' = 'false' THEN 'ok'
          WHEN (SELECT max(locked_at) FROM public.shedlock WHERE locked_by = '$old_host') > timezone('utc', clock_timestamp()) - interval '90 seconds' THEN 'ok'
          ELSE 'unknown' END
  FROM public.shedlock
 WHERE locked_by = '$old_host'
   AND lock_until - locked_at > CASE WHEN name IN ('guest-intake-deadline-scan', 'lease-period-scan', 'legal-approver-anonymize',
         'legal-approver-phone-encrypt', 'legal-link-log-purge', 'legal-retention-sweep', 'marketing-reconfirm-scan',
         'office-data-purge-scan', 'tax-document-pending-scan', 'terms-hash-check')
       THEN interval '301 seconds' ELSE interval '61 seconds' END;
SQL
}
query() { DB_QUERY_LIMIT_SECONDS=30 db_split_query "$DB_MIGRATOR_USERNAME" "$SPLIT_MIGRATOR_PASSWORD"; }
quiet_now() {
    local seen
    seen=$(connections "$port") || return 1
    [ "$seen" = 0 ] || return 1
    seen=$( { work_query "'$old_host'"; unresolved_sql; } | query) || return 1
    [ "$seen" = "$IDLE_WORK"$'\n'"open:0"$'\n'"$JOBS_DONE" ]
}
ask() {
    local -n reply=$2
    echo "$1" >&"$hold_in" || return 1
    read -r -t 15 reply <&"$hold_out"
}
HOLD_ALIVE="SELECT 'held:' || count(*) FROM pg_locks WHERE pid = pg_backend_pid() AND granted AND mode = 'ShareRowExclusiveLock' AND relation IN ('public.shedlock'::regclass, 'public.import_batch'::regclass, 'public.billing_charge_attempt'::regclass, 'public.refund_request'::regclass);"
stop_under_hold() {
    local started=$SECONDS answer="" open="" overrun="" opened="" left="" held="" state="" seen=""
    if ! read -r -t 45 answer <&"$hold_out" || [ "$answer" != "$IDLE_WORK" ]; then return 1; fi
    if ! read -r -t 15 open <&"$hold_out" || [ "$open" != "open:0" ]; then return 1; fi
    if ! read -r -t 15 overrun <&"$hold_out" || [ "$overrun" != "$JOBS_DONE" ]; then return 1; fi
    if ! read -r -t 15 opened <&"$hold_out" || ! [[ "$opened" =~ ^opened:([0-9a-z/\',]+)$ ]]; then return 1; fi
    local list=${BASH_REMATCH[1]}
    sleep 3 || return 1
    ask "SELECT 'remaining:' || count(*) FROM pg_locks WHERE locktype = 'virtualxid' AND granted AND virtualtransaction IN ($list);" left || return 1
    [ "$left" = "remaining:0" ] || return 1
    seen=$(connections "$port") || return 1
    [ "$seen" = 0 ] || return 1
    live_route || return 2
    seen=$(compose_id "$service") || return 2
    [ "$seen" = "$old_id" ] || return 2
    require_change_window 600 "stop" || return 2
    ask "$HOLD_ALIVE" held || return 1
    [ "$held" = "held:4" ] && [ $((SECONDS - started)) -le 80 ] || return 1
    STOP_TRIED=true
    timeout -k 5s 60s docker stop -t 40 "$old_id" >/dev/null || return 2
    state=$(quick docker inspect -f '{{.State.Running}} {{.State.OOMKilled}} {{.State.ExitCode}}' "$old_id") || return 2
    [[ "$state" =~ ^false\ false\ (0|143)$ ]] || return 2
    held=""
    ask "$HOLD_ALIVE" held || return 2
    [ "$held" = "held:4" ] || return 2
    echo "ROLLBACK;" >&"$hold_in" || return 2
}
retire() {
    local tries outcome hold_pid hold_in hold_out
    seen=$(connections "$port") && [ "$seen" = 0 ] || return 1
    sleep 1 || return 1
    for tries in $(seq 1 ${TRIES:-3}); do
        if quiet_now; then
            trap '' PIPE
            coproc HOLD { DB_QUERY_LIMIT_SECONDS=175 db_split_query "$DB_MIGRATOR_USERNAME" "$SPLIT_MIGRATOR_PASSWORD"; }
            hold_pid=$HOLD_PID
            exec {hold_out}<&"${HOLD[0]}" {hold_in}>&"${HOLD[1]}"
            eval "exec ${HOLD[1]}>&-"
            {
                echo "BEGIN; SET LOCAL idle_in_transaction_session_timeout = '170s'; LOCK TABLE public.shedlock, public.import_batch, public.billing_charge_attempt, public.refund_request IN SHARE ROW EXCLUSIVE MODE NOWAIT;"
                work_query "'$old_host'"
                unresolved_sql
                echo "SELECT 'opened:' || COALESCE(string_agg(quote_literal(l.virtualtransaction), ','), quote_literal('none')) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid WHERE l.locktype = 'virtualxid' AND l.granted AND a.datname = current_database() AND a.usename NOT IN (session_user, 'rdsadmin');"
            } >&"$hold_in" 2>/dev/null || true
            outcome=0
            stop_under_hold 2>/dev/null || outcome=$?
            exec {hold_in}>&- {hold_out}<&-
            if ! wait "$hold_pid" && [ "$outcome" = 0 ]; then outcome=2; fi
            trap - PIPE
            [ "$outcome" = 1 ] || return "$outcome"
        fi
        sleep 5 || return 1
    done
    return 1
}
