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

ANALYZE public.customer;
ANALYZE public.property;
ANALYZE public.contract;
SQL
    scale_source_sql="SELECT count(*) || '|' ||
        sum(hashtextextended(concat_ws('|', id, office_id, name, phone, secondary_phone, deleted_at,
            managing_membership_id, retention_until), 0))
        FROM public.customer WHERE data_source = 'v93-entry-scale'"
    scale_source_before=$(migrator -c "$scale_source_sql")
    [[ "$scale_source_before" == '1240000|'* ]]
    printf '%s\n' "$scale_source_before" > "${SAIRO_V93_PROBE_DIR}/source-before.txt"
    printf 'phase,started_epoch_ms,elapsed_ms\n' > "${SAIRO_V93_PROBE_DIR}/stages.csv"
    scale_mark initial

    for relation in customer property contract; do
        scale_write_loop "$relation" > "${SAIRO_V93_PROBE_DIR}/$relation.csv" &
        scale_workers+=("$!")
    done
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
}

scale_write_loop() {
    local relation="$1" started outcome office id assignment
    case "$relation" in
        customer) assignment="secondary_phone='021234567'" ;;
        property) assignment="name='V93 concurrent member write'" ;;
        contract) assignment="updated_at=clock_timestamp()" ;;
        *) return 1 ;;
    esac
    read -r office id < <(migrator -F ' ' -c "SELECT office_id, max(id)
        FROM public.$relation GROUP BY office_id ORDER BY office_id LIMIT 1")
    printf 'epoch_ms,elapsed_ms,outcome\n'
    while [[ ! -e "${SAIRO_V93_PROBE_DIR}/stop" ]]; do
        started=$(date +%s%3N)
        outcome=ok
        if ! sql sairo_member_runtime isolated-member -c "SET application_name='v93-proof-$relation';
            SET statement_timeout='20s'; BEGIN;
            UPDATE public.$relation SET $assignment WHERE office_id=$office AND id=$id;
            ROLLBACK;" >> "${SAIRO_V93_PROBE_DIR}/$relation.out" 2>&1; then
            outcome=error
        fi
        printf '%s,%s,%s\n' "$started" "$(( $(date +%s%3N) - started ))" "$outcome"
        sleep 1
    done
} # The workers keep each original fixture row unchanged.

scale_mark() {
    [[ -n "${SAIRO_V93_PROBE_DIR:-}" ]] || return 0
    migrator -F ',' -c "SELECT '$1', extract(epoch FROM clock_timestamp()), pg_current_wal_insert_lsn(),
        pg_database_size(current_database())" >> "${SAIRO_V93_PROBE_DIR}/checkpoints.csv"
    "${compose[@]}" exec -T db df -k /var/lib/postgresql/data +        > "${SAIRO_V93_PROBE_DIR}/disk-$1.txt"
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
    local source_after
    source_after=$(migrator -c "$scale_source_sql")
    printf '%s\n' "$source_after" > "${SAIRO_V93_PROBE_DIR}/source-after.txt"
    [[ "$source_after" == "$scale_source_before" ]]
    [[ $(migrator -c "SELECT count(*) = 1240000 AND count(DISTINCT c.office_id) = 2
        AND bool_and(r.phone_pair_keys IS NOT NULL) FROM public.customer c
        JOIN public.customer_exact_search_row r ON (r.id, r.office_id)=(c.id, c.office_id)
        WHERE c.data_source='v93-entry-scale'") == t ]]
    echo "V93_SCALE_SOURCE_PASS 1240000 original rows and scoped search projections verified"
}
