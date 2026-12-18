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
SQL
source_snapshot="SELECT count(*) || '|' || md5(string_agg(
    concat_ws('|', id, office_id, name, phone, secondary_phone, managing_membership_id, retention_until),
    E'\n' ORDER BY id)) FROM public.customer WHERE data_source = 'v93-entry-proof'"
source_before=$(migrator -c "$source_snapshot")
[[ $source_before == '2|'* ]]
echo "V93_ENTRY_PASS incoming schema and coverage are V93; preserved two customers in two offices"

"${compose[@]}" run --rm --no-deps -T -e SPRING_FLYWAY_TARGET=114 migrate
[[ $(migrator -c 'SELECT max(version::int) FROM public.flyway_schema_history WHERE success') == 114 ]]
[[ $(migrator -c "$coverage_comment") == sairo-split-grants-through=93 ]]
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
[[ $(migrator -c 'SELECT max(version::int) FROM public.flyway_schema_history WHERE success') == 115 ]]
[[ $(migrator -c "$coverage_comment") == sairo-split-grants-through=93 ]]
pending_search_rows="SELECT count(*) FROM public.customer c
    JOIN public.customer_exact_search_row r ON r.id = c.id AND r.office_id = c.office_id
    WHERE c.data_source = 'v93-entry-proof' AND r.phone_pair_keys IS NULL"
[[ $(migrator -c "$pending_search_rows") == 2 ]]
migrator -c "SELECT public.sairo_customer_exact_phone_pair_backfill(
    (SELECT min(id) - 1 FROM public.customer WHERE data_source = 'v93-entry-proof'), 1)" >/dev/null
[[ $(migrator -c "$pending_search_rows") == 1 ]]
echo "V115_PARTIAL_PASS deferred DDL, one committed backfill batch, one source row still pending and coverage V93"

ddl_start=$(date +%s%3N)
"${compose[@]}" run --rm --no-deps -T \
    -e "SPRING_FLYWAY_INIT_SQLS=SET sairo.defer_customer_phone_pair_backfill = 'on'" migrate
echo "V116_DDL_RUNNER_MS=$(( $(date +%s%3N) - ddl_start ))"
[[ $(migrator -c 'SELECT max(version::int) FROM public.flyway_schema_history WHERE success') == 116 ]]
[[ $(migrator -c "$coverage_comment") == sairo-split-grants-through=93 ]]
[[ $(migrator -c "$pending_search_rows") == 1 ]]
[[ $(migrator -c "SELECT to_regclass('public.ix_customer_exact_visible_name_trgm') IS NULL") == t ]]
echo "V116_DEFER_PASS history at V116, coverage at V93, one pending source row, no eager name index"
""".strip()

script = script.replace(first_migration, rehearsal)
grant_hook = "\napply_split_grants\nif [[ $(migrator"
if script.count(grant_hook) != 1:
    raise ValueError("Expected one split grants entry point before starting HTTP services")

check = r"""
backfill_start=$(date +%s%3N)
apply_split_grants
echo "V115_BACKFILL_V116_INDEX_AND_GRANTS_MS=$(( $(date +%s%3N) - backfill_start ))"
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
echo "V116_RESUME_PASS source rows unchanged, tenant-scoped pair 80 present, concurrent name index verified"
""".strip()

script = script.replace(grant_hook, "\n" + check + "\nif [[ $(migrator")
smoke.write_text(script, encoding="utf-8")
