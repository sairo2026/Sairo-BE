start_v93_scale_probe() {
    export SAIRO_V93_PROBE_DIR="${GITHUB_WORKSPACE}/v93-scale-proof"
    mkdir -p "${SAIRO_V93_PROBE_DIR}"
    migrator <<'SQL'
INSERT INTO public.customer (office_id, name, phone, secondary_phone, managing_membership_id,
    data_source, data_purpose, retention_until, deleted_at)
SELECT m.office_id, 'Synthetic migration customer ' || n,
       '010-' || lpad((n / 10000)::text, 4, '0') || '-' || lpad((n % 10000)::text, 4, '0'),
       CASE WHEN n % 4 = 0 THEN '02-' || lpad((n % 10000000)::text, 7, '0') END,
       m.id, 'v93-entry-scale', 'isolated migration', current_date + 30,
       CASE WHEN n % 63 = 0 THEN now() END
FROM public.office_membership m
JOIN public.office o ON o.id = m.office_id
CROSS JOIN generate_series(1, 620000) n
WHERE o.real_estate_license_number IN ('V93-ENTRY-1', 'V93-ENTRY-2');

INSERT INTO public.customer_demand_condition (customer_id, deal_type)
SELECT id, 'SALE' FROM public.customer WHERE data_source='v93-entry-scale' AND id % 10 <> 0;

INSERT INTO public.customer_merge_log (primary_customer_id, merged_customer_id, executed_by_membership_id)
SELECT root.id, member.id, root.managing_membership_id
FROM public.customer root
JOIN public.customer member ON member.office_id = root.office_id
WHERE root.data_source='v93-entry-scale' AND root.name='Synthetic migration customer 8'
    AND member.data_source='v93-entry-scale'
    AND member.name IN ('Synthetic migration customer 9', 'Synthetic migration customer 10');

WITH seed_property AS (
    INSERT INTO public.property (office_id, category_id, name, address, managing_membership_id, registration_stage)
    SELECT m.office_id, (SELECT min(id) FROM public.property_category WHERE is_system),
           'V93 scale property ' || n, 'Synthetic address', m.id, 'ACTIVE'
    FROM public.office_membership m
    JOIN public.office o ON o.id = m.office_id
    CROSS JOIN generate_series(1, 2000) n
    WHERE o.real_estate_license_number IN ('V93-ENTRY-1', 'V93-ENTRY-2')
    RETURNING id, office_id, managing_membership_id
)
INSERT INTO public.contract (office_id, property_id, managing_membership_id, deal_type)
SELECT office_id, id, managing_membership_id, 'SALE' FROM seed_property;

INSERT INTO public.task (office_id, title, assignee_membership_id, due_date, status)
SELECT office_id, 'V93 scale task ' || id, managing_membership_id,
       current_date - 30 + (id % 90)::integer,
       CASE WHEN id % 100 < 40 THEN 'TODO' WHEN id % 100 < 95 THEN 'DONE' ELSE 'CANCELLED' END
FROM public.customer
WHERE data_source='v93-entry-scale' AND id % 2 = 0;

ANALYZE public.customer;
ANALYZE public.customer_demand_condition;
ANALYZE public.property;
ANALYZE public.contract;
ANALYZE public.task;
SQL
    scale_source_sql="SELECT count(*) || '|' ||
        sum(hashtextextended(concat_ws('|', id, office_id, name, phone, secondary_phone, deleted_at,
            managing_membership_id, retention_until), 0))
        FROM public.customer WHERE data_source = 'v93-entry-scale'"
    scale_source_before=$(migrator -c "$scale_source_sql")
    [[ "$scale_source_before" == '1240000|'* ]]
    [[ $(migrator -c "SELECT count(*) FROM public.customer_demand_condition d
        JOIN public.customer c ON c.id=d.customer_id WHERE c.data_source='v93-entry-scale'") == 1116000 ]]
    printf '%s\n' "$scale_source_before" > "${SAIRO_V93_PROBE_DIR}/source-before.txt"
    scale_task_sql="SELECT count(*) || '|' ||
        sum(hashtextextended(concat_ws('|', id, office_id, title, assignee_membership_id,
            due_date, due_time, status, source_type, source_id), 0))
        FROM public.task WHERE title LIKE 'V93 scale task %'"
    scale_task_before=$(migrator -c "$scale_task_sql")
    [[ "$scale_task_before" == '620000|'* ]]
    printf '%s\n' "$scale_task_before" > "${SAIRO_V93_PROBE_DIR}/tasks-before.txt"
    printf 'phase,started_epoch_ms,elapsed_ms\n' > "${SAIRO_V93_PROBE_DIR}/stages.csv"
    scale_mark initial

    for relation in customer property contract; do
        migrator -F ' ' -c "SELECT office_id, max(id)
            FROM public.$relation GROUP BY office_id ORDER BY office_id LIMIT 1" \
            > "${SAIRO_V93_PROBE_DIR}/target-$relation.txt"
        scale_write_loop "$relation" > "${SAIRO_V93_PROBE_DIR}/$relation.csv" &
        scale_workers+=("$!")
    done
    migrator -F ' ' -c "SELECT office_id, max(id) FROM public.task
        WHERE status='TODO' AND title LIKE 'V93 scale task %'
        GROUP BY office_id ORDER BY office_id LIMIT 1" > "${SAIRO_V93_PROBE_DIR}/target-task.txt"
    scale_write_loop task > "${SAIRO_V93_PROBE_DIR}/task.csv" &
    scale_workers+=("$!")
    migrator -F ' ' -c "SELECT min(c.id), max(c.id) FROM public.customer c
        JOIN public.office o ON o.id=c.office_id
        WHERE c.data_source='v93-entry-scale' AND o.real_estate_license_number='V93-ENTRY-1'" \
        > "${SAIRO_V93_PROBE_DIR}/target-role.txt"
    scale_role_loop > "${SAIRO_V93_PROBE_DIR}/role.csv" &
    scale_workers+=("$!")
    scale_v109_writes &
    scale_workers+=("$!")
    (
        printf 'epoch_ms,blocked_writes,wal_lsn,db_bytes\n'
        while [[ ! -e "${SAIRO_V93_PROBE_DIR}/stop" ]]; do
            stats=$(sql boundary_admin isolated-admin -F ',' -c "SELECT count(*) FILTER (WHERE wait_event_type='Lock'
                      AND application_name LIKE 'v93-proof-%'), pg_current_wal_insert_lsn(),
                      pg_database_size(current_database()) FROM pg_stat_activity") || break
            printf '%s,%s\n' "$(date +%s%3N)" "$stats"
            sleep 2
        done
    ) > "${SAIRO_V93_PROBE_DIR}/resources.csv" &
    scale_workers+=("$!")
    local started
    started=$(date +%s%3N)
    sleep 8
    scale_stage ready-v93 "$started"
}

scale_write_sample() {
    local started="$1" result="$2" output="$3" ended
    ended=$(date +%s%3N)
    printf '%s,%s,%s,%s\n' "$started" "$((ended - started))" "$result" \
        "$(awk '/^Time: / { total += $2; count++ } END { if (count) printf "%.3f", total }' <<<"$output")"
}

scale_v109_writes() {
    local relation jobs=()
    while [[ ! -e "${SAIRO_V93_PROBE_DIR}/v109-write-probe.start" ]]; do
        [[ ! -e "${SAIRO_V93_PROBE_DIR}/stop" ]] || return 0
        sleep 0.05
    done
    for relation in customer property contract; do
        scale_write_loop "$relation" once > "${SAIRO_V93_PROBE_DIR}/v109-$relation.csv" &
        jobs+=("$!")
    done
    scale_role_loop once > "${SAIRO_V93_PROBE_DIR}/v109-role.csv" &
    jobs+=("$!")
    wait "${jobs[@]}"
}

scale_write_loop() {
    local relation="$1" frequency="${2:-repeat}" started outcome office id assignment output
    case "$relation" in
        customer) assignment="secondary_phone='021234567'" ;;
        property) assignment="name='V93 concurrent member write'" ;;
        contract) assignment="updated_at=clock_timestamp()" ;;
        task) assignment="due_time=TIME '17:15'" ;;
        *) return 1 ;;
    esac
    read -r office id < "${SAIRO_V93_PROBE_DIR}/target-$relation.txt"
    printf 'epoch_ms,elapsed_ms,outcome,postgres_statement_ms\n'
    while [[ ! -e "${SAIRO_V93_PROBE_DIR}/stop" ]]; do
        started=$(date +%s%3N)
        outcome=ok
        if ! output=$(sql sairo_member_runtime isolated-member 2>&1 <<SQL
SET application_name='v93-proof-$relation';
SET statement_timeout='20s';
BEGIN;
\timing on
UPDATE public.$relation SET $assignment WHERE office_id=$office AND id=$id;
\timing off
ROLLBACK;
SQL
        ); then
            outcome=error
            printf '%s\n' "$output" >> "${SAIRO_V93_PROBE_DIR}/$relation.out"
        fi
        scale_write_sample "$started" "$outcome" "$output"
        [[ "$frequency" != once ]] || return 0
        sleep 1
    done
} # The workers keep each original fixture row unchanged.

scale_role_loop() {
    local frequency="${1:-repeat}" first second started outcome output
    read -r first second < "${SAIRO_V93_PROBE_DIR}/target-role.txt"
    printf 'epoch_ms,elapsed_ms,outcome,postgres_statement_ms\n'
    while [[ ! -e "${SAIRO_V93_PROBE_DIR}/stop" ]]; do
        started=$(date +%s%3N)
        outcome=ok
        if ! output=$(sql sairo_member_runtime isolated-member 2>&1 <<SQL
SET application_name='v93-proof-role';
SET statement_timeout='20s';
BEGIN;
\timing on
INSERT INTO public.customer_demand_condition (customer_id, deal_type)
VALUES ($first, 'SALE') RETURNING id AS condition_id
\gset
UPDATE public.customer_demand_condition SET customer_id=$second WHERE id=:condition_id;
DELETE FROM public.customer_demand_condition WHERE id=:condition_id;
\timing off
ROLLBACK;
SQL
        ); then
            outcome=error
            printf '%s\n' "$output" >> "${SAIRO_V93_PROBE_DIR}/role.out"
        fi
        scale_write_sample "$started" "$outcome" "$output"
        [[ "$frequency" != once ]] || return 0
        sleep 1
    done
}

scale_mark() {
    [[ -n "${SAIRO_V93_PROBE_DIR:-}" ]] || return 0
    migrator -F ',' -c "SELECT '$1', extract(epoch FROM clock_timestamp()), pg_current_wal_insert_lsn(),
        pg_database_size(current_database())" >> "${SAIRO_V93_PROBE_DIR}/checkpoints.csv"
    "${compose[@]}" exec -T db df -k /var/lib/postgresql/data > "${SAIRO_V93_PROBE_DIR}/disk-$1.txt"
}

scale_stage() {
    [[ -n "${SAIRO_V93_PROBE_DIR:-}" ]] || return 0
    printf '%s,%s,%s\n' "$1" "$2" "$(( $(date +%s%3N) - $2 ))" >> "${SAIRO_V93_PROBE_DIR}/stages.csv"
}

stop_v93_scale_probe() {
    [[ -n "${SAIRO_V93_PROBE_DIR:-}" ]] || return 0
    touch "${SAIRO_V93_PROBE_DIR}/stop"
    wait "${scale_workers[@]}" || true
}

verify_v93_scale_probe() {
    stop_v93_scale_probe
    scale_mark verified
    local source_after task_after
    source_after=$(migrator -c "$scale_source_sql")
    printf '%s\n' "$source_after" > "${SAIRO_V93_PROBE_DIR}/source-after.txt"
    [[ "$source_after" == "$scale_source_before" ]]
    task_after=$(migrator -c "$scale_task_sql")
    printf '%s\n' "$task_after" > "${SAIRO_V93_PROBE_DIR}/tasks-after.txt"
    [[ "$task_after" == "$scale_task_before" ]]
    [[ $(migrator -c "SELECT count(*) = 1240000 AND count(DISTINCT c.office_id) = 2
        AND bool_and(r.phone_pair_keys IS NOT NULL) FROM public.customer c
        JOIN public.customer_exact_search_row r ON (r.id, r.office_id)=(c.id, c.office_id)
        WHERE c.data_source='v93-entry-scale'") == t ]]
    [[ $(migrator -c "SELECT count(*) = 1240000 AND count(*) FILTER (WHERE has_role_relation) = 1116000
        FROM public.customer WHERE data_source='v93-entry-scale'") == t ]]
    [[ $(migrator -c "SELECT count(*)=4 AND bool_and(l.merged_role_relation=c.has_role_relation AND l.office_id=c.office_id)
        FROM public.customer_merge_log l JOIN public.customer c ON c.id=l.merged_customer_id
        WHERE c.data_source='v93-entry-scale'") == t ]]
    echo "V93_SCALE_SOURCE_PASS 1240000 original rows and scoped search projections verified"
}
