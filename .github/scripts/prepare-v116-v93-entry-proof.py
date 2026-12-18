import os
from pathlib import Path

smoke = Path("deploy/db-runtime/smoke.sh")
script = smoke.read_text(encoding="utf-8")

first_migration = '"${compose[@]}" run --rm --no-deps -T migrate'
if script.count(first_migration) != 1:
    raise ValueError("Expected one candidate migration entry point")

rehearsal = r"""
"${compose[@]}" run --rm --no-deps -T -e SPRING_FLYWAY_TARGET=93 migrate
[[ $(migrator -c 'SELECT max(version::int) FROM public.flyway_schema_history WHERE success') == 93 ]]
apply_split_grants
coverage_comment="SELECT obj_description('public.flyway_schema_history'::regclass, 'pg_class')"
[[ $(migrator -c "$coverage_comment") == sairo-split-grants-through=93 ]]
migrator <<'SQL'
WITH source(n) AS (VALUES (1), (2)),
users AS (
    INSERT INTO public.app_user(name, kakao_provider_key)
    SELECT 'V93 entry proof ' || n, 'v93-entry-proof-' || n FROM source
    RETURNING id, right(kakao_provider_key, 1) AS key
),
offices AS (
    INSERT INTO public.office (
        name, entity_type, registration_authority, real_estate_license_number,
        business_registration_number, representative_name, representative_phone, address)
    SELECT 'V93 entry proof ' || n, 'INDIVIDUAL', 'Synthetic authority', 'V93-ENTRY-' || n,
           '000000002' || n, 'Synthetic owner', '010-0000-003' || n, 'Synthetic address'
    FROM source
    RETURNING id, right(real_estate_license_number, 1) AS key
),
members AS (
    INSERT INTO public.office_membership (office_id, user_id, role, status, approved_at)
    SELECT o.id, u.id, 'OWNER', 'APPROVED', now()
    FROM offices o JOIN users u USING (key)
    RETURNING id, office_id
)
INSERT INTO public.customer (
    office_id, name, phone, secondary_phone, managing_membership_id, data_source,
    data_purpose, retention_until)
SELECT office_id, 'V93 entry proof ' || office_id, '0-8-0', '0-8', id,
       'v93-entry-proof', 'synthetic migration verification', current_date + 30
FROM members;
INSERT INTO public.customer_demand_condition (customer_id, deal_type)
SELECT min(id), 'SALE' FROM public.customer WHERE data_source='v93-entry-proof';
SQL
source_snapshot="SELECT count(*) || '|' || md5(string_agg(
    concat_ws('|', id, office_id, name, phone, secondary_phone, managing_membership_id, retention_until),
    E'\n' ORDER BY id)) FROM public.customer WHERE data_source = 'v93-entry-proof'"
source_before=$(migrator -c "$source_snapshot")
[[ $source_before == '2|'* ]]
echo "V93_ENTRY_PASS incoming schema and coverage are V93; preserved two customers in two offices"

if [[ "${V93_PROOF_LARGE:-false}" == true ]]; then
    start_v93_scale_probe
fi
ddl_start=$(date +%s%3N)
"${compose[@]}" run --rm --no-deps -T -e SPRING_FLYWAY_TARGET=114 \
    -e "SPRING_FLYWAY_INIT_SQLS=SET sairo.defer_customer_phone_pair_backfill = 'on'" migrate
scale_stage v94-v114 "$ddl_start"
[[ $(migrator -c 'SELECT max(version::int) FROM public.flyway_schema_history WHERE success') == 114 ]]
[[ $(migrator -c "$coverage_comment") == sairo-split-grants-through=93 ]]
[[ $(migrator -c "SELECT to_regclass('public.ix_customer_without_role_relation') IS NULL
    AND to_regclass('public.ix_customer_active_without_role_search') IS NULL
    AND to_regclass('public.ix_customer_office_visible_cover') IS NULL
    AND to_regclass('public.ix_customer_office_name_contact_key') IS NULL
    AND to_regclass('public.ix_customer_office_active_name_id') IS NULL
    AND to_regclass('public.ix_customer_office_name_secondary_contact_key') IS NULL") == t ]]
migrator -c 'CREATE TABLE public.customer_exact_phone_pair (synthetic_collision boolean)'
failure_log=$(mktemp)
if "${compose[@]}" run --rm --no-deps -T -e SPRING_FLYWAY_TARGET=115 migrate >"$failure_log" 2>&1; then
    cat "$failure_log" >&2
    exit 1
fi
cat "$failure_log"
grep -Fq 'relation "customer_exact_phone_pair" already exists' "$failure_log"
[[ $(migrator -c "
    SELECT NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version = '115' OR NOT success)
        AND NOT EXISTS (SELECT FROM information_schema.columns
                         WHERE table_schema = 'public' AND table_name = 'customer_exact_search_row'
                           AND column_name = 'phone_pair_keys')
        AND to_regprocedure('public.sairo_customer_exact_phone_pairs(text,text)') IS NULL
        AND (SELECT count(*) FROM information_schema.columns
             WHERE table_schema = 'public' AND table_name = 'customer_exact_phone_pair'
               AND column_name = 'synthetic_collision') = 1") == t ]]
[[ $(migrator -c "$source_snapshot") == "$source_before" ]]
migrator -c 'DROP TABLE public.customer_exact_phone_pair'
echo "V115_FAILURE_PASS DDL failed at the isolated collision and rolled back without a Flyway edit"

ddl_start=$(date +%s%3N)
"${compose[@]}" run --rm --no-deps -T \
    -e SPRING_FLYWAY_TARGET=115 -e "SPRING_FLYWAY_INIT_SQLS=SET sairo.defer_customer_phone_pair_backfill = 'on'" migrate
echo "V115_DDL_RUNNER_MS=$(( $(date +%s%3N) - ddl_start ))"
scale_stage v115-deferred-ddl "$ddl_start"
[[ $(migrator -c 'SELECT max(version::int) FROM public.flyway_schema_history WHERE success') == 115 ]]
[[ $(migrator -c "$coverage_comment") == sairo-split-grants-through=93 ]]
pending_search_rows="SELECT count(*) FROM public.customer c
    JOIN public.customer_exact_search_row r ON r.id = c.id AND r.office_id = c.office_id
    WHERE c.data_source = 'v93-entry-proof' AND r.phone_pair_keys IS NULL"
missing_search_rows="SELECT count(*) FROM public.customer c
    LEFT JOIN public.customer_exact_search_row r ON r.id = c.id AND r.office_id = c.office_id
    WHERE c.data_source = 'v93-entry-proof' AND r.id IS NULL"
[[ $(migrator -c "$missing_search_rows") == 2 ]]
migrator -c "INSERT INTO public.customer_exact_search_row (id, office_id, archived, name_folded, phone_digit_bits)
    SELECT c.id, c.office_id, c.deleted_at IS NOT NULL, lower(c.name),
           public.sairo_exact_customer_phone_bits(coalesce(c.phone, '') || coalesce(c.secondary_phone, ''))
    FROM public.customer c WHERE c.data_source = 'v93-entry-proof' ORDER BY c.id LIMIT 1"
[[ $(migrator -c "$pending_search_rows") == 1 ]]
migrator -c "SELECT public.sairo_customer_exact_phone_pair_backfill(
    (SELECT min(id) - 1 FROM public.customer WHERE data_source = 'v93-entry-proof'), 1)" >/dev/null
[[ $(migrator -c "$pending_search_rows") == 0 ]]
[[ $(migrator -c "$missing_search_rows") == 1 ]]
echo "V115_PARTIAL_PASS one committed projection and phone batch, one missing projection and coverage V93"

ddl_start=$(date +%s%3N)
"${compose[@]}" run --rm --no-deps -T \
    -e "SPRING_FLYWAY_INIT_SQLS=SET sairo.defer_customer_phone_pair_backfill = 'on'" migrate
echo "V116_DDL_RUNNER_MS=$(( $(date +%s%3N) - ddl_start ))"
scale_stage v116-deferred-ddl "$ddl_start"
[[ $(migrator -c 'SELECT max(version::int) FROM public.flyway_schema_history WHERE success') == 116 ]]
[[ $(migrator -c "$coverage_comment") == sairo-split-grants-through=93 ]]
[[ $(migrator -c "$pending_search_rows") == 0 ]]
[[ $(migrator -c "$missing_search_rows") == 1 ]]
[[ $(migrator -c "SELECT to_regclass('public.ix_customer_exact_visible_name_trgm') IS NULL
    AND to_regclass('public.ix_task_todo_office_due_cover') IS NULL") == t ]]
echo "V116_DEFER_PASS history at V116, coverage at V93, one missing projection, no eager indexes"
""".strip()

script = script.replace(first_migration, rehearsal)
script = script.replace(
    'trap cleanup EXIT',
    'source "$GITHUB_WORKSPACE/.github/scripts/v93-scale-proof.sh"\n'
    'scale_workers=()\n'
    'trap cleanup EXIT',
    1,
)
script = script.replace(
    '    trap - EXIT', '    stop_v93_scale_probe\n    trap - EXIT', 1
)
psql_dispatch = r'''        docker --context default compose -p "$SAIRO_SMOKE_PROJECT" -f "$SAIRO_SMOKE_COMPOSE" \
            exec -T -e PGPASSWORD="$PGPASSWORD" db psql -h 127.0.0.1 \
            -d "$PGDATABASE" -U "$PGUSER" "$@"'''
if script.count(psql_dispatch) != 1:
    raise ValueError("Expected one smoke psql dispatcher")
script = script.replace(
    psql_dispatch,
    r'''        local input_file stage_start stage_name argument result=0
        input_file=$(readlink "/proc/$BASHPID/fd/0") || input_file=""
        stage_start=$(date +%s%3N)
        if [[ -n "${SAIRO_V93_PROBE_DIR:-}" && "${input_file##*/}" == backfill-v109.sql ]]; then
            printf '%s\n' "$stage_start" > "${SAIRO_V93_PROBE_DIR}/v109-write-probe.start"
        fi
''' + psql_dispatch + r''' || result=$?
        if [[ -n "${SAIRO_V93_PROBE_DIR:-}" && "$input_file" == *.sql ]]; then
            stage_name="${input_file##*/}"
            if [[ "$stage_name" == build-customer-search-indexes.sql ]]; then
                for argument in "$@"; do
                    if [[ "$argument" == index_version=* ]]; then
                        stage_name="build-customer-search-v${argument#*=}"
                        break
                    fi
                done
            fi
            case "$stage_name" in
                backfill-v101.sql|build-v101.sql|build-customer-search-v*|backfill-v109.sql|backfill-v110.sql|reconcile-v112.sql|build-v114.sql|backfill-v115.sql|build-v116.sql|verify-v116.sql)
                    printf '%s,%s,%s\n' "$stage_name" "$stage_start" \
                        "$(( $(date +%s%3N) - stage_start ))" >> "${SAIRO_V93_PROBE_DIR}/stages.csv"
                    ;;
            esac
        fi
        return "$result"''',
)
grant_hook = "\napply_split_grants\nif [[ $(migrator"
if script.count(grant_hook) != 1:
    raise ValueError("Expected one split grants entry point before starting HTTP services")

check = r"""
backfill_start=$(date +%s%3N)
apply_split_grants
echo "V115_BACKFILL_V116_INDEX_AND_GRANTS_MS=$(( $(date +%s%3N) - backfill_start ))"
scale_stage v115-backfill-v116-index-and-grants "$backfill_start"
[[ $(migrator -c "$coverage_comment") == sairo-split-grants-through=116 ]]
[[ $(migrator -c "$source_snapshot") == "$source_before" ]]
[[ $(migrator -c "
    SELECT count(*) = 2 AND count(DISTINCT c.office_id) = 2
        AND bool_and(NOT p.archived AND NOT p.merged_member)
    FROM public.customer c
    JOIN public.customer_exact_phone_pair p ON (p.office_id, p.customer_id) = (c.office_id, c.id)
    WHERE c.data_source = 'v93-entry-proof' AND p.pair = 80") == t ]]
[[ $(migrator < "$workdir/verify-v115.sql") == t ]]
[[ $(migrator < "$workdir/verify-v116.sql") == t ]]
[[ $(migrator < "$workdir/verify-v101.sql") == t ]]
[[ $(migrator < "$workdir/verify-v114.sql") == t ]]
echo "V116_RESUME_PASS source rows unchanged, tenant-scoped pair 80 present, concurrent indexes verified"
if [[ "${V93_PROOF_LARGE:-false}" == true ]]; then
    verify_v93_scale_probe
    exit 0
fi
SAIRO_DB_SMOKE_IMAGE=sairo-be:runtime "${compose[@]}" run --rm --no-deps -T migrate
[[ $(migrator -c "$coverage_comment") == sairo-split-grants-through=116 ]]
echo "ROLLBACK_IMAGE_FLYWAY_PASS old Java image validates the same V116 migration history"
""".strip()

script = script.replace(grant_hook, "\n" + check + "\nif [[ $(migrator")
smoke.write_text(script, encoding="utf-8", newline="\n")

compose = smoke.with_name("compose.smoke.yml")
definition = compose.read_text(encoding="utf-8")
image = "    image: postgres:17-alpine"
if definition.count(image) != 1:
    raise ValueError("Expected one isolated database service")
definition = definition.replace(image, "    image: postgres:17.10-alpine")
if os.environ.get("V93_PROOF_LARGE") == "true":
    image = "    image: postgres:17.10-alpine"
    definition = definition.replace(
        image,
        "    image: postgres:17.10-alpine\n"
        "    cpus: 2.0\n"
        '    shm_size: "256m"\n'
        '    command: ["postgres", "-c", "shared_buffers=184648kB", "-c", "effective_cache_size=369296kB",\n'
        '              "-c", "max_connections=79", "-c", "jit=off", "-c", "work_mem=4096kB",\n'
        '              "-c", "max_parallel_workers_per_gather=2"]',
    )
compose.write_text(definition, encoding="utf-8", newline="\n")
