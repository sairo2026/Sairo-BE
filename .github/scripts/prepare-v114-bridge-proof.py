import sys
from pathlib import Path


def replace_once(contents, before, after):
    if contents.count(before) != 1:
        raise SystemExit(f"unexpected smoke script: {before!r}")
    return contents.replace(before, after, 1)


smoke = Path("deploy/db-runtime/smoke.sh").read_text(encoding="utf-8")
smoke = replace_once(smoke, "apply_split_grants() (\n", r'''
apply_split_grants() (
    grants_dir=$(mktemp -d)
    image_container=
    trap 'if [[ -n "$image_container" ]]; then docker rm "$image_container" >/dev/null; fi
          rm -rf -- "$grants_dir"' EXIT
    image_container=$(docker create --network none "$SAIRO_DB_SMOKE_GRANTS_IMAGE")
    docker cp "$image_container:/app/runtime-grants/." "$grants_dir/"
    for resource in split-apply.sh verify-v111.sql verify-v112.sql apply-v113.sql verify-v113.sql verify-v114.sql; do
        cmp "$workdir/$resource" "$grants_dir/$resource"
    done
    echo "V114 이전 API 이미지에 포함된 런타임 권한 파일 확인"
'''.lstrip())
smoke = replace_once(smoke, 'bash "$workdir/split-apply.sh" apply',
                     'bash "$grants_dir/split-apply.sh" apply')
smoke = replace_once(smoke, '"${compose[@]}" run --rm --no-deps -T migrate\n', r'''
reject_migration() {
    local file="$1" collision="$2" failure
    if failure=$("${compose[@]}" run --rm --no-deps -T migrate 2>&1); then
        printf '실패를 유도한 마이그레이션이 성공했습니다. %s\n' "$file" >&2
        return 1
    fi
    if ! grep -Fq "$file" <<< "$failure" || ! grep -Fq "$collision" <<< "$failure"; then
        printf '%s\n' "$failure" >&2
        return 1
    fi
}

"${compose[@]}" run --rm --no-deps -T -e SPRING_FLYWAY_TARGET=110 migrate
[[ $(migrator -c "SELECT max(version::int) FROM public.flyway_schema_history WHERE success AND version ~ '^[0-9]+$'") == 110 ]]

migrator -c "CREATE TABLE public.ix_customer_office_name_secondary_contact_key (failure_probe integer)"
reject_migration "V111__index_customer_secondary_contact_match.sql" 'relation "ix_customer_office_name_secondary_contact_key" already exists'
[[ $(migrator -c "SELECT NOT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE version = '111' OR NOT success)") == t ]]
migrator -c "DROP TABLE public.ix_customer_office_name_secondary_contact_key"
"${compose[@]}" run --rm --no-deps -T -e SPRING_FLYWAY_TARGET=111 migrate
[[ $(migrator < "$workdir/verify-v111.sql") == t ]]

migrator -c "CREATE TABLE public.ix_customer_exact_merged_scope (failure_probe integer)"
reject_migration "V112__separate_customer_exact_merge_members.sql" 'relation "ix_customer_exact_merged_scope" already exists'
[[ $(migrator -c "SELECT NOT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE version = '112' OR NOT success)
    AND NOT EXISTS (SELECT FROM pg_catalog.pg_attribute
        WHERE attrelid = 'public.customer_exact_search_row'::regclass
          AND attname = 'merged_member' AND NOT attisdropped)
    AND to_regprocedure('public.sairo_customer_exact_merge_member_sync()') IS NULL") == t ]]
migrator -c "DROP TABLE public.ix_customer_exact_merged_scope"
"${compose[@]}" run --rm --no-deps -T -e SPRING_FLYWAY_TARGET=112 migrate
[[ $(migrator < "$workdir/verify-v112.sql") == t ]]

migrator <<'SQL'
CREATE FUNCTION public.sairo_property_active_count_sync() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RETURN NULL; END; $$;
SQL
reject_migration "V113__count_active_properties_by_office.sql" 'function "sairo_property_active_count_sync" already exists'
[[ $(migrator -c "SELECT to_regclass('public.property_active_count') IS NULL
    AND NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version = '113' OR NOT success)
    AND NOT EXISTS (SELECT FROM pg_catalog.pg_trigger WHERE tgname = 'property_active_count_sync')") == t ]]
migrator -c "DROP FUNCTION public.sairo_property_active_count_sync()"
"${compose[@]}" run --rm --no-deps -T -e SPRING_FLYWAY_TARGET=113 migrate
[[ $(migrator -c "SELECT count(*) FROM public.flyway_schema_history WHERE version = '113' AND success") == 1 ]]

migrator -c "CREATE TABLE public.ix_customer_active_without_role_search (failure_probe integer)"
reject_migration "V114__index_visible_customer_other_role_search.sql" 'relation "ix_customer_active_without_role_search" already exists'
[[ $(migrator -c "SELECT NOT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE version = '114' OR NOT success)
    AND (SELECT relkind = 'r' FROM pg_catalog.pg_class
    WHERE oid = 'public.ix_customer_active_without_role_search'::regclass)") == t ]]
migrator -c "DROP TABLE public.ix_customer_active_without_role_search"
"${compose[@]}" run --rm --no-deps -T migrate
[[ $(migrator < "$workdir/verify-v114.sql") == t ]]
SAIRO_DB_SMOKE_IMAGE="${SAIRO_DB_SMOKE_RUNTIME_IMAGE:?}" \
    "${compose[@]}" run --rm --no-deps -T migrate
echo "V111~V114 실패 트랜잭션 원복, 재적용 및 이전 API 이미지의 Flyway 검증 통과"
'''.lstrip())
Path(sys.argv[1]).write_text(smoke, encoding="utf-8", newline="\n")
