#!/usr/bin/env bash
set -euo pipefail

workdir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
project="sairo-db-smoke-$(date +%s)-$$"
compose=(docker --context default compose -p "$project" -f "$workdir/compose.smoke.yml")
runtime_bundle=$(mktemp -d)
image_container=""

cleanup() {
    local result=$?
    trap - EXIT
    if (( result != 0 )); then
        "${compose[@]}" ps -a >&2 || true
        "${compose[@]}" logs --tail 50 member operator router >&2 || true
    fi
    if [[ -n $image_container ]]; then
        docker --context default rm "$image_container" >/dev/null || result=1
    fi
    rm -rf -- "$runtime_bundle"
    "${compose[@]}" down --volumes --remove-orphans >&2 || result=1
    exit "$result"
}
trap cleanup EXIT

sql() {
    local role=$1 password=$2
    shift 2
    "${compose[@]}" exec -T -e PGPASSWORD="$password" db psql \
        -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -d boundary_test -U "$role" "$@"
}

migrator() { sql boundary_migrator isolated-migrator "$@"; }

apply_split_grants() (
    export SAIRO_SMOKE_PROJECT="$project" SAIRO_SMOKE_COMPOSE="$workdir/compose.smoke.yml"
    psql() {
        docker --context default compose -p "$SAIRO_SMOKE_PROJECT" -f "$SAIRO_SMOKE_COMPOSE" \
            exec -T -e PGPASSWORD="$PGPASSWORD" db psql -h 127.0.0.1 \
            -d "$PGDATABASE" -U "$PGUSER" "$@"
    }
    export -f psql
    PGHOST=127.0.0.1 PGDATABASE=boundary_test PGSSLMODE=disable SAIRO_PSQL=local \
        SAIRO_DB_MIGRATOR_USER=boundary_migrator SAIRO_DB_MIGRATOR_PASSWORD=isolated-migrator \
        bash "$runtime_bundle/split-apply.sh" apply
)

image_container=$(docker --context default create --network none "${SAIRO_DB_SMOKE_IMAGE:-sairo-be:ci}")
docker --context default cp "$image_container:/app/runtime-grants/." "$runtime_bundle"
shopt -s nullglob
for source in "$workdir"/split-apply.sh "$workdir"/mark-split.sql \
    "$workdir"/{apply,backfill,build,reconcile,verify}-*.sql; do
    cmp "$source" "$runtime_bundle/${source##*/}"
done
shopt -u nullglob
docker --context default rm "$image_container" >/dev/null
image_container=""
echo "RUNTIME_BUNDLE_PASS packaged split-apply scripts match the reviewed sources"

"${compose[@]}" up -d --wait db redis
sql boundary_admin isolated-admin < "$workdir/revoke-public.sql"
member_verifier=$(SAIRO_SCRAM_PASSWORD=isolated-member python3 "$workdir/scram_verifier.py")
operator_verifier=$(SAIRO_SCRAM_PASSWORD=isolated-operator python3 "$workdir/scram_verifier.py")
"${compose[@]}" exec -T -e PGPASSWORD=isolated-admin -e SAIRO_MEMBER_VERIFIER="$member_verifier" \
    -e SAIRO_OPERATOR_VERIFIER="$operator_verifier" db psql -X -qAt -v ON_ERROR_STOP=1 \
    -h 127.0.0.1 -d boundary_test -U boundary_admin < "$workdir/create-runtime-roles.sql"
echo "ROLE_PASS runtime roles were provisioned with client-side SCRAM verifiers"
"${compose[@]}" run --rm --no-deps -T migrate
migrator < "$workdir/apply-v52.sql"
trusted_migration=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history
    WHERE script = 'V' || version || '__operator_trusted_devices.sql' AND success")
if [[ $trusted_migration == 1 ]]; then
    migrator < "$workdir/apply-trusted-devices.sql"
    sql sairo_operator_runtime isolated-operator -c \
        "SELECT count(*) FROM public.operator_trusted_device; SELECT count(*) FROM public.operator_trusted_refresh_token" >/dev/null
    for relation in operator_trusted_device operator_trusted_refresh_token; do
        if [[ $(migrator -c "SELECT has_table_privilege('sairo_member_runtime', 'public.$relation', 'SELECT,INSERT,UPDATE,DELETE')") != f ]]; then
            echo "Unexpected member grant on $relation" >&2
            exit 1
        fi
    done
    echo "ACL_PASS trusted-device tables are operator-only"
else
    echo "ACL_SKIP trusted-device migration is not present in this image"
fi
commerce_migrations=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history
    WHERE success AND version IN ('54', '55', '56')")
if [[ $commerce_migrations == 3 ]]; then
    migrator < "$workdir/apply-v54-v56.sql"
    sql sairo_member_runtime isolated-member -c \
        "SELECT count(*) FROM public.billing_flat_rate_contract; SELECT count(*) FROM public.billing_launch_promotion_policy_revision" >/dev/null
    sql sairo_operator_runtime isolated-operator -c \
        "SELECT count(*) FROM public.billing_flat_rate_contract; SELECT count(*) FROM public.billing_launch_promotion_policy_revision" >/dev/null
    echo "ACL_PASS V54 through V56 tables are granted to the intended runtimes only"
else
    echo "ACL_SKIP V54 through V56 are not present in this image"
fi
paid_conversion_migration=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '57'")
if [[ $paid_conversion_migration == 1 ]]; then
    migrator < "$workdir/apply-v57.sql"
    sql sairo_member_runtime isolated-member -c         "SELECT count(*) FROM public.billing_flat_rate_paid_consent" >/dev/null
    sql sairo_operator_runtime isolated-operator -c         "SELECT count(*) FROM public.billing_flat_rate_paid_consent" >/dev/null
    echo "ACL_PASS V57 paid consent table is granted to the intended runtimes only"
    policy_migration=$(migrator -c "
        SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '58'")
    if [[ $policy_migration == 1 ]]; then
        sql sairo_member_runtime isolated-member -c             "SELECT id, action, effective_at, joined_from, joined_through, free_months, capacity, public_title, public_description, proposed_by_operator_id, approved_at FROM public.billing_launch_promotion_policy_revision LIMIT 0" >/dev/null
        for hidden in internal_description evidence_reference approved_by_operator_id proposed_at; do
            if sql sairo_member_runtime isolated-member -c                 "SELECT $hidden FROM public.billing_launch_promotion_policy_revision LIMIT 0" >/dev/null 2>&1; then
                echo "Unexpected member access to billing_launch_promotion_policy_revision.$hidden" >&2
                exit 1
            fi
        done
        sql sairo_operator_runtime isolated-operator -c             "SELECT internal_description FROM public.billing_launch_promotion_policy_revision LIMIT 0" >/dev/null
        echo "ACL_PASS member reads only the public promotion policy columns"
    else
        echo "ACL_SKIP V58 is not present in this image"
    fi
else
    echo "ACL_SKIP V57 is not present in this image"
fi
launch_paid_migration=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '61'")
if [[ $launch_paid_migration == 1 ]]; then
    migrator < "$workdir/apply-v61.sql"
    sql sairo_member_runtime isolated-member -c \
        "SELECT id, program_code, action, application_starts_at, application_ends_at, first_payment_discount_percent, free_months_after_first_payment, eligible_plan_codes, capacity, first_payment_deadline_at, public_visible, public_title, public_description FROM public.billing_launch_paid_promotion_policy_revision LIMIT 0; SELECT count(*) FROM public.billing_launch_paid_promotion_claim; SELECT count(*) FROM public.billing_launch_paid_promotion_benefit; SELECT count(*) FROM public.billing_launch_paid_promotion_withdrawal; SELECT count(*) FROM public.billing_launch_paid_promotion_benefit_failure" >/dev/null
    for hidden in internal_description evidence_reference approved_by_operator_id proposed_at; do
        if sql sairo_member_runtime isolated-member -c \
            "SELECT $hidden FROM public.billing_launch_paid_promotion_policy_revision LIMIT 0" >/dev/null 2>&1; then
            echo "Unexpected member access to billing_launch_paid_promotion_policy_revision.$hidden" >&2
            exit 1
        fi
    done
    if sql sairo_member_runtime isolated-member -c \
        "SELECT count(*) FROM public.billing_promotion_issuance_revision" >/dev/null 2>&1; then
        echo "Unexpected member access to billing_promotion_issuance_revision" >&2
        exit 1
    fi
    sql sairo_operator_runtime isolated-operator -c \
        "SELECT internal_description FROM public.billing_launch_paid_promotion_policy_revision LIMIT 0; SELECT count(*) FROM public.billing_promotion_issuance_revision; SELECT count(*) FROM public.billing_launch_paid_promotion_claim; SELECT count(*) FROM public.billing_launch_paid_promotion_benefit; SELECT count(*) FROM public.billing_launch_paid_promotion_withdrawal; SELECT count(*) FROM public.billing_launch_paid_promotion_benefit_failure" >/dev/null
    for durable in billing_launch_paid_promotion_withdrawal billing_launch_paid_promotion_benefit_failure; do
        for runtime in member operator; do
            if sql "sairo_${runtime}_runtime" "isolated-$runtime" -c \
                "DELETE FROM public.$durable WHERE false" >/dev/null 2>&1; then
                echo "Unexpected $runtime delete access to $durable" >&2
                exit 1
            fi
        done
    done
    echo "ACL_PASS V61 launch paid promotion tables are granted to the intended runtimes only"
else
    echo "ACL_SKIP V61 is not present in this image"
fi
representative_migration=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '62'")
if [[ $representative_migration == 1 ]]; then
    migrator < "$workdir/apply-v62.sql"
    probe_operator=$(migrator -c "
        INSERT INTO public.operator_account (kakao_provider_key, name, status, mfa_enabled, totp_secret_encrypted)
        VALUES ('boundary-v62-probe', 'Boundary probe', 'ACTIVE', true, 'enc') RETURNING id" | head -n 1)
    probe_event=$(migrator -c "
        INSERT INTO public.trial_event (name, starts_at, ends_at, status, created_by_operator_id)
        VALUES ('Boundary probe event', now(), now() + interval '1 day', 'DRAFT', $probe_operator)
        RETURNING id" | head -n 1)
    [[ $(sql sairo_member_runtime isolated-member -c \
        "SELECT public.ops_is_active_representative($probe_operator)") == f ]]
    # 회원 실행 계정은 운영자 테이블을 못 읽어도 결정자 검사가 권한 오류 없이 규칙 위반으로 끝나야 한다.
    if out=$(sql sairo_member_runtime isolated-member -c \
        "UPDATE public.trial_event SET approved_by_operator_id = created_by_operator_id WHERE id = $probe_event" 2>&1); then
        echo "Member runtime self-approved a trial event" >&2
        exit 1
    fi
    grep -q "must differ from created_by_operator_id" <<<"$out"
    if out=$(sql sairo_operator_runtime isolated-operator -c \
        "INSERT INTO public.operator_role_assignment (operator_account_id, role) VALUES ($probe_operator, 'REPRESENTATIVE')" 2>&1); then
        echo "Operator runtime wrote a representative role row directly" >&2
        exit 1
    fi
    grep -q "only through the representative functions" <<<"$out"
    if out=$(sql sairo_operator_runtime isolated-operator -c \
        "SELECT public.ops_grant_representative($probe_operator, $probe_operator, 'boundary probe')" 2>&1); then
        echo "A non-representative granted the representative role" >&2
        exit 1
    fi
    grep -q "not an active representative" <<<"$out"
    for call in "ops_grant_representative($probe_operator, $probe_operator, 'boundary probe')" \
        "ops_assign_representative($probe_operator, 'x', 'boundary probe')"; do
        role=sairo_member_runtime password=isolated-member
        [[ $call == ops_assign* ]] && role=sairo_operator_runtime password=isolated-operator
        if out=$(sql "$role" "$password" -c "SELECT public.$call" 2>&1); then
            echo "Unexpected EXECUTE for $role on $call" >&2
            exit 1
        fi
        grep -q "permission denied" <<<"$out"
    done
    migrator -c "DELETE FROM public.trial_event WHERE id = $probe_event;
        DELETE FROM public.operator_account WHERE id = $probe_operator" >/dev/null
    echo "ACL_PASS V62 representative functions and role-row guard hold for both runtimes"
else
    echo "ACL_SKIP V62 is not present in this image"
fi
role_check=$(sed -n "/^DB_SPLIT_ROLE_CHECK_SQL=\$(cat <<'SQL'\$/,/^SQL\$/p" "$workdir/../deploy.sh" | sed '1d;$d')
coverage_check=$(sed -n "/^DB_SPLIT_COVERAGE_SQL=\$(cat <<'SQL'\$/,/^SQL\$/p" "$workdir/../deploy.sh" | sed '1d;$d')
[[ -n $role_check && -n $coverage_check ]]
[[ $(migrator <<<"$coverage_check") == f ]]
bash "$workdir/test-split-status.sh"
apply_split_grants
if [[ $(migrator -c "SELECT to_regclass('public.billing_general_flat_rate_evidence') IS NOT NULL") == t ]]; then
    [[ $(migrator -c "SELECT has_table_privilege('sairo_member_runtime','public.billing_general_flat_rate_evidence','INSERT')
        AND NOT has_table_privilege('sairo_member_runtime','public.billing_general_flat_rate_evidence','UPDATE,DELETE')
        AND has_table_privilege('sairo_operator_runtime','public.billing_general_flat_rate_evidence','SELECT')
        AND NOT has_table_privilege('sairo_operator_runtime','public.billing_general_flat_rate_evidence','INSERT,UPDATE,DELETE')") == t ]]
fi
if [[ $(migrator -c "SELECT to_regclass('public.guest_privacy_notice_confirmation') IS NOT NULL") == t ]]; then
    [[ $(migrator -c "SELECT has_table_privilege('sairo_operator_runtime','public.guest_privacy_notice_confirmation','SELECT')
        AND has_table_privilege('sairo_operator_runtime','public.guest_privacy_notice_confirmation','INSERT')
        AND NOT has_table_privilege('sairo_operator_runtime','public.guest_privacy_notice_confirmation','UPDATE,DELETE')
        AND NOT has_table_privilege('sairo_member_runtime','public.guest_privacy_notice_confirmation','SELECT,INSERT,UPDATE,DELETE')") == t ]]
fi
if [[ $(migrator -c "SELECT to_regclass('public.enterprise_quote_acceptance_evidence') IS NOT NULL") == t ]]; then
    [[ $(migrator -c "SELECT has_table_privilege('sairo_member_runtime','public.enterprise_quote_acceptance_evidence','SELECT')
        AND has_table_privilege('sairo_member_runtime','public.enterprise_quote_acceptance_evidence','INSERT')
        AND NOT has_table_privilege('sairo_member_runtime','public.enterprise_quote_acceptance_evidence','UPDATE,DELETE,TRUNCATE')
        AND NOT has_table_privilege('sairo_operator_runtime','public.enterprise_quote_acceptance_evidence','SELECT,INSERT,UPDATE,DELETE,TRUNCATE')") == t ]]
fi
[[ $(sql sairo_member_runtime isolated-member -v role=sairo_member_runtime -v operator=false <<<"$role_check") == t ]]
[[ $(sql sairo_operator_runtime isolated-operator -v role=sairo_operator_runtime -v operator=true <<<"$role_check") == t ]]
[[ $(migrator <<<"$coverage_check") == t ]]
[[ $(migrator < "$workdir/verify-split.sql") == t ]]
echo "PREFLIGHT_PASS deploy role checks, grant coverage marker and verification accept the applied grants"
migrator < "$workdir/smoke-seed.sql"

"${compose[@]}" up -d member
"${compose[@]}" run --rm --no-deps -T probe wait-member
[[ $(migrator -c "SELECT count(*) FROM public.shedlock") == 0 ]]
[[ $(migrator -c "SELECT status FROM public.platform_announcement WHERE title = 'boundary scheduler announcement'") == SCHEDULED ]]
echo "SCHEDULER_PASS member runtime left ShedLock empty"

"${compose[@]}" up -d operator router
"${compose[@]}" run --rm --no-deps -T probe

for ((attempt = 0; attempt < 30; attempt++)); do
    locks=$(migrator -c "SELECT count(*) FROM public.shedlock
      WHERE locked_by = 'boundary-operator'
        AND name IN ('billing-cycle', 'ops-announcement-publish', 'visit-request-expiry')")
    published=$(migrator -c "SELECT status FROM public.platform_announcement
      WHERE title = 'boundary scheduler announcement'")
    if [[ $locks == 3 && $published == PUBLISHED ]]; then break; fi
    sleep 2
done
[[ $locks == 3 ]]
[[ $published == PUBLISHED ]]
[[ $(migrator -c "SELECT count(*) FROM public.system_job_run
    WHERE job_name = 'ops-announcement-publish' AND status = 'SUCCESS' AND error_code IS NULL") == 1 ]]
[[ $(migrator -c "SELECT count(*) FROM public.shedlock WHERE locked_by <> 'boundary-operator'") == 0 ]]
echo "SCHEDULER_PASS operator owns billing, announcement and visit expiry locks and published the announcement"

# Direct SQL readback on the other login confirms the HTTP commit and issuance invariants.
issued=$(sql sairo_operator_runtime isolated-operator -c "
    SELECT (SELECT count(*) FROM public.billing_launch_trial_entitlement) = 1
       AND (SELECT count(*) FROM public.promotion_period WHERE charged_amount = 0) = 1
       AND (SELECT count(*) FROM public.subscription WHERE status = 'TRIAL') = 1
       AND NOT EXISTS (SELECT FROM public.billing_invoice)
       AND NOT EXISTS (SELECT FROM public.billing_charge_attempt)
       AND NOT EXISTS (SELECT FROM public.subscription_purchase_consent)")
[[ $issued == t ]]
echo "SQL_PASS V52 shared readback and no billing side effects"

v120_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '120'")
if [[ "$v120_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v120.sql") == t ]]
    migrator -c 'GRANT DELETE ON TABLE public.stored_file_retention TO sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v120.sql") == f ]]
    migrator -c 'REVOKE DELETE ON TABLE public.stored_file_retention FROM sairo_operator_runtime'
    migrator -c 'GRANT SELECT ON TABLE public.stored_file_retention TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v120.sql") == f ]]
    migrator -c 'REVOKE SELECT ON TABLE public.stored_file_retention FROM sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v120.sql") == t ]]
    [[ $(sql sairo_operator_runtime isolated-operator -c "
        WITH row AS (
            INSERT INTO public.stored_file_retention (target_type, target_id, rule_code, anchor_at, due_at)
            VALUES ('IMPORT_SOURCE_FILE', 1, 'IMPORT_SOURCE_FILE', now(), now() + interval '30 days')
            RETURNING id)
        SELECT count(*) = 1 FROM row") == t ]]
    migrator -c "DELETE FROM public.stored_file_retention WHERE target_id = 1 AND target_type = 'IMPORT_SOURCE_FILE'"
    echo "SQL_PASS V120 file retention tables and grants"
fi
role_relation_migration=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '101'")
v119_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '119'")
if [[ "$v119_installed" == 1 ]]; then
    v119_sql="$workdir/../../src/main/resources/db/migration/V119__index_office_created_at_lists.sql"
    [[ $(migrator < "$workdir/verify-v119.sql") == t ]]
    migrator -c 'GRANT EXECUTE ON FUNCTION public.sairo_customer_summary_compact(boolean) TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v119.sql") == f ]]
    migrator -c 'REVOKE EXECUTE ON FUNCTION public.sairo_customer_summary_compact(boolean) FROM sairo_member_runtime'
    migrator -c 'GRANT EXECUTE ON FUNCTION public.sairo_customer_summary_after_statement() TO sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v119.sql") == f ]]
    migrator -c 'REVOKE EXECUTE ON FUNCTION public.sairo_customer_summary_after_statement() FROM sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v119.sql") == t ]]
    migrator -c 'DROP INDEX public.ix_customer_office_created_active, public.ix_customer_office_created_archived, public.ix_property_office_created_active, public.ix_property_office_created_archived, public.ix_customer_office_updated_cover'
    if { echo 'BEGIN;'; cat "$v119_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V119 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator < "$workdir/verify-v119.sql") == f ]]
    [[ $(migrator -c "SELECT count(*) FROM pg_class WHERE relname IN (
        'ix_customer_office_created_active', 'ix_customer_office_created_archived',
        'ix_property_office_created_active', 'ix_property_office_created_archived',
        'ix_customer_office_updated_cover')") == 0 ]]
fi
v121_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '121'")
if [[ "$v121_installed" == 1 ]]; then
    v121_sql="$workdir/../../src/main/resources/db/migration/V121__index_office_search.sql"
    [[ $(migrator < "$workdir/verify-v121.sql") == t ]]
    migrator -c 'DROP INDEX public.ix_office_search_name_trgm, public.ix_office_search_business_number, public.ix_office_search_license_number'
    [[ $(migrator < "$workdir/verify-v121.sql") == f ]]
    if { echo 'BEGIN;'; cat "$v121_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V121 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator < "$workdir/verify-v121.sql") == f ]]
    [[ $(migrator -c "SELECT count(*) FROM pg_class WHERE relname IN (
        'ix_office_search_name_trgm', 'ix_office_search_business_number',
        'ix_office_search_license_number')") == 0 ]]
fi
v126_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '126'")
if [[ "$v126_installed" == 1 ]]; then
    v126_sql="$workdir/../../src/main/resources/db/migration/V126__index_property_address_detail_search.sql"
    [[ $(migrator < "$workdir/verify-v126.sql") == t ]]
    migrator -c 'DROP INDEX public.ix_property_address_detail_key_trgm'
    [[ $(migrator < "$workdir/verify-v126.sql") == f ]]
    if { echo 'BEGIN;'; cat "$v126_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V126 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator < "$workdir/verify-v126.sql") == f ]]
    [[ $(migrator -c "SELECT count(*) FROM pg_class WHERE relname = 'ix_property_address_detail_key_trgm'") == 0 ]]
    [[ $(migrator < "$workdir/verify-v126-index.sql") == f ]]
    migrator -c "CREATE INDEX ix_property_address_detail_key_trgm ON public.property
        USING gin (regexp_replace(coalesce(address_detail, ''), '\\s+', '', 'g') public.gin_trgm_ops)"
    [[ $(migrator < "$workdir/verify-v126-index.sql") == f ]]
    [[ $(migrator < "$workdir/verify-v126.sql") == f ]]
    migrator < "$workdir/build-v126.sql"
    [[ $(migrator < "$workdir/verify-v126-index.sql") == f ]]
    migrator -c 'DROP INDEX public.ix_property_address_detail_key_trgm'
    migrator -c "CREATE INDEX ix_property_address_detail_key_trgm ON public.property
        USING gin (lower(regexp_replace(coalesce(address_detail, ''), '\\s+', ' ', 'g')) public.gin_trgm_ops)"
    [[ $(migrator < "$workdir/verify-v126-index.sql") == f ]]
    [[ $(migrator < "$workdir/verify-v126.sql") == f ]]
    migrator -c 'DROP INDEX public.ix_property_address_detail_key_trgm'
    migrator -c "CREATE INDEX ix_property_address_detail_key_trgm ON public.property
        USING gin (lower(regexp_replace(coalesce(address_detail, ''), '\\s+', '::text', 'g')) public.gin_trgm_ops)"
    [[ $(migrator < "$workdir/verify-v126-index.sql") == f ]]
    [[ $(migrator < "$workdir/verify-v126.sql") == f ]]
    migrator -c 'DROP INDEX public.ix_property_address_detail_key_trgm'
    migrator < "$workdir/build-v126.sql"
    [[ $(migrator < "$workdir/verify-v126-index.sql") == t ]]
    [[ $(migrator < "$workdir/verify-v126.sql") == t ]]
    echo "V126 pg_get_expr: $(migrator -c "SELECT pg_get_expr(i.indexprs, i.indrelid, false)
        FROM pg_index i WHERE i.indexrelid = to_regclass('public.ix_property_address_detail_key_trgm')")"
    migrator < "$v126_sql"
    [[ $(migrator < "$workdir/verify-v126.sql") == t ]]
    [[ $(migrator -c "SELECT count(*) FROM pg_class WHERE relname = 'ix_property_address_detail_key_trgm'") == 1 ]]
fi
v122_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '122'")
if [[ "$v122_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v122.sql") == t ]]
    migrator -c 'GRANT UPDATE ON TABLE public.legal_notice_confirmation TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v122.sql") == f ]]
    migrator -c 'REVOKE UPDATE ON TABLE public.legal_notice_confirmation FROM sairo_member_runtime'
    migrator -c 'GRANT DELETE ON TABLE public.legal_notice_confirmation TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v122.sql") == f ]]
    migrator -c 'REVOKE DELETE ON TABLE public.legal_notice_confirmation FROM sairo_member_runtime'
    migrator -c 'GRANT SELECT ON TABLE public.legal_notice_confirmation TO sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v122.sql") == f ]]
    migrator -c 'REVOKE SELECT ON TABLE public.legal_notice_confirmation FROM sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v122.sql") == t ]]
    [[ $(sql sairo_member_runtime isolated-member -c "
        WITH row AS (
            INSERT INTO public.legal_notice_confirmation
                (route_code, item_code, notice_version, content_sha256, user_id, confirmation_kind)
            SELECT 'SIGNUP', 'LN_SIGNUP_ROLE_SCOPE', 'smoke', repeat('a', 64), min(id), 'INITIAL'
            FROM public.app_user
            RETURNING id)
        SELECT count(*) = 1 FROM row") == t ]]
    if sql sairo_member_runtime isolated-member -c "UPDATE public.legal_notice_confirmation SET notice_version = 'x'"; then
        echo "V122 확인 기록 수정이 회원 런타임에서 성공했습니다" >&2
        exit 1
    fi
    if sql sairo_member_runtime isolated-member -c "DELETE FROM public.legal_notice_confirmation"; then
        echo "V122 확인 기록 삭제가 회원 런타임에서 성공했습니다" >&2
        exit 1
    fi
    if migrator -c "UPDATE public.legal_notice_confirmation SET notice_version = 'x'"; then
        echo "V122 확인 기록 수정 방지 트리거가 소유자 수정을 막지 못했습니다" >&2
        exit 1
    fi
    if migrator -c "DELETE FROM public.legal_notice_confirmation"; then
        echo "V122 확인 기록 삭제 방지 트리거가 소유자 삭제를 막지 못했습니다" >&2
        exit 1
    fi
    migrator -c "TRUNCATE TABLE public.legal_notice_confirmation"
    echo "SQL_PASS V122 legal notice confirmation table, append-only guard and grants"
fi
v123_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '123'")
if [[ "$v123_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v123.sql") == t ]]
    migrator -c 'REVOKE ALL ON TABLE public.office_membership FROM sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v123.sql") == f ]]
    migrator -c 'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.office_membership TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v123.sql") == t ]]
    migrator < "$workdir/apply-v123.sql"
    [[ $(sql sairo_member_runtime isolated-member -c "
        WITH changed AS (
            UPDATE public.office_membership
            SET legal_identity = 'UNCONFIRMED', legal_identity_confirmed_by_membership_id = id,
                legal_identity_confirmed_at = now()
            WHERE id = (SELECT min(id) FROM public.office_membership)
            RETURNING id)
        SELECT count(*) = 1 FROM changed") == t ]]
    if sql sairo_member_runtime isolated-member -c "UPDATE public.office_membership SET legal_identity = 'WRONG' WHERE id = (SELECT min(id) FROM public.office_membership)"; then
        echo "V123 허용하지 않는 법적 신분 값이 저장되었습니다" >&2
        exit 1
    fi
    if sql sairo_member_runtime isolated-member -c "UPDATE public.office_membership SET legal_identity_confirmed_at = NULL WHERE id = (SELECT min(id) FROM public.office_membership)"; then
        echo "V123 확인 정보가 일부만 비는 상태가 저장되었습니다" >&2
        exit 1
    fi
    migrator -c "UPDATE public.office_membership SET legal_identity = NULL, legal_identity_confirmed_by_membership_id = NULL, legal_identity_confirmed_at = NULL WHERE legal_identity IS NOT NULL"
    echo "SQL_PASS V123 member legal identity columns, constraints and grants"
fi
v124_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '124'")
if [[ "$v124_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v124.sql") == t ]]
    migrator -c 'REVOKE SELECT ON TABLE public.terms_catalog FROM sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v124.sql") == f ]]
    migrator -c 'GRANT SELECT ON TABLE public.terms_catalog TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v124.sql") == t ]]
    migrator < "$workdir/apply-v124.sql"
    [[ $(migrator -c "SELECT count(*) FROM public.terms_catalog
        WHERE terms_code IN ('GUEST_LINK_CONSENT_CUSTOMER', 'GUEST_LINK_CONSENT_APPROVER')
          AND terms_version = '1.0'") == 2 ]]
    echo "SQL_PASS V124 guest link consent terms rows and grants"
fi
v125_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '125'")
if [[ "$v125_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v125.sql") == t ]]
    migrator -c 'GRANT SELECT (reason) ON TABLE public.billing_live_office_opening_event TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v125.sql") == f ]]
    migrator -c 'REVOKE SELECT (reason) ON TABLE public.billing_live_office_opening_event FROM sairo_member_runtime'
    migrator -c 'GRANT INSERT ON TABLE public.billing_live_office_opening_event TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v125.sql") == f ]]
    migrator -c 'REVOKE INSERT ON TABLE public.billing_live_office_opening_event FROM sairo_member_runtime'
    migrator -c 'GRANT UPDATE ON TABLE public.billing_live_office_opening_event TO sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v125.sql") == f ]]
    migrator -c 'REVOKE UPDATE ON TABLE public.billing_live_office_opening_event FROM sairo_operator_runtime'
    migrator -c 'GRANT DELETE ON TABLE public.billing_live_office_opening_event TO sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v125.sql") == f ]]
    migrator -c 'REVOKE DELETE ON TABLE public.billing_live_office_opening_event FROM sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v125.sql") == t ]]
    [[ $(sql sairo_member_runtime isolated-member -c "SELECT public.billing_live_office_open(min(id)) FROM public.office") == f ]]
    [[ $(sql sairo_operator_runtime isolated-operator -c "
        WITH row AS (
            INSERT INTO public.billing_live_office_opening_event (office_id, action, operator_id, reason)
            SELECT (SELECT min(id) FROM public.office), 'OPEN',
                   (SELECT min(id) FROM public.operator_account), 'smoke'
            RETURNING id)
        SELECT count(*) = 1 FROM row") == t ]]
    [[ $(sql sairo_member_runtime isolated-member -c "SELECT public.billing_live_office_open(min(id)) FROM public.office") == t ]]
    if sql sairo_member_runtime isolated-member -c "SELECT reason FROM public.billing_live_office_opening_event"; then
        echo "V125 개방 사유가 회원 런타임에서 조회됐습니다" >&2
        exit 1
    fi
    if sql sairo_member_runtime isolated-member -c "INSERT INTO public.billing_live_office_opening_event (office_id, action, operator_id, reason) VALUES (1, 'CLOSE', 1, 'x')"; then
        echo "V125 개방 이력 추가가 회원 런타임에서 성공했습니다" >&2
        exit 1
    fi
    if sql sairo_operator_runtime isolated-operator -c "UPDATE public.billing_live_office_opening_event SET reason = 'x'"; then
        echo "V125 개방 이력 수정이 운영자 런타임에서 성공했습니다" >&2
        exit 1
    fi
    if sql sairo_operator_runtime isolated-operator -c "DELETE FROM public.billing_live_office_opening_event"; then
        echo "V125 개방 이력 삭제가 운영자 런타임에서 성공했습니다" >&2
        exit 1
    fi
    if migrator -c "UPDATE public.billing_live_office_opening_event SET reason = 'x'"; then
        echo "V125 개방 이력 수정 방지 트리거가 소유자 수정을 막지 못했습니다" >&2
        exit 1
    fi
    if migrator -c "DELETE FROM public.billing_live_office_opening_event"; then
        echo "V125 개방 이력 삭제 방지 트리거가 소유자 삭제를 막지 못했습니다" >&2
        exit 1
    fi
    if sql sairo_operator_runtime isolated-operator -c "
        INSERT INTO public.billing_live_office_opening_event (office_id, action, operator_id, reason)
        SELECT (SELECT min(id) FROM public.office), 'OPEN',
               (SELECT min(id) FROM public.operator_account), 'smoke'"; then
        echo "V125 이미 열린 사무소의 중복 개방이 성공했습니다" >&2
        exit 1
    fi
    [[ $(sql sairo_operator_runtime isolated-operator -c "
        WITH row AS (
            INSERT INTO public.billing_live_office_opening_event (office_id, action, operator_id, reason)
            SELECT (SELECT min(id) FROM public.office), 'CLOSE',
                   (SELECT min(id) FROM public.operator_account), 'smoke'
            RETURNING id)
        SELECT count(*) = 1 FROM row") == t ]]
    [[ $(sql sairo_member_runtime isolated-member -c "SELECT public.billing_live_office_open(min(id)) FROM public.office") == f ]]
    migrator -c "TRUNCATE TABLE public.billing_live_office_opening_event"
    echo "SQL_PASS V125 live billing office opening history, append-only guard and grants"
fi
v127_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '127'")
if [[ "$v127_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v127.sql") == t ]]
    migrator -c 'GRANT UPDATE ON TABLE public.work_assignment_event TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v127.sql") == f ]]
    migrator -c 'REVOKE UPDATE ON TABLE public.work_assignment_event FROM sairo_member_runtime'
    migrator -c 'GRANT TRUNCATE ON TABLE public.work_share TO sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v127.sql") == f ]]
    migrator -c 'REVOKE TRUNCATE ON TABLE public.work_share FROM sairo_operator_runtime'
    migrator -c 'GRANT SELECT ON TABLE public.work_share TO PUBLIC'
    [[ $(migrator < "$workdir/verify-v127.sql") == f ]]
    migrator -c 'REVOKE SELECT ON TABLE public.work_share FROM PUBLIC'
    [[ $(migrator < "$workdir/verify-v127.sql") == t ]]
    [[ $(sql sairo_member_runtime isolated-member -c "
        WITH row AS (
            INSERT INTO public.work_assignment_event (office_id, target_type, target_id, action,
                to_membership_id, actor_membership_id, created_at)
            SELECT office_id, 'TASK', 1, 'ASSIGN', id, id, now()
            FROM public.office_membership ORDER BY id LIMIT 1
            RETURNING id)
        SELECT count(*) = 1 FROM row") == t ]]
    [[ $(sql sairo_operator_runtime isolated-operator -c "
        WITH row AS (
            INSERT INTO public.work_share (office_id, target_type, target_id, membership_id,
                shared_by_membership_id, created_at)
            SELECT office_id, 'TASK', 1, id, id, now()
            FROM public.office_membership ORDER BY id LIMIT 1
            RETURNING target_id)
        SELECT count(*) = 1 FROM row") == t ]]
    if sql sairo_member_runtime isolated-member -c "UPDATE public.work_assignment_event SET action = 'RECALL'"; then
        echo "V127 배정 이력 수정이 회원 런타임에서 성공했습니다" >&2
        exit 1
    fi
    if sql sairo_operator_runtime isolated-operator -c "TRUNCATE TABLE public.work_share"; then
        echo "V127 공동 담당 비우기가 운영자 런타임에서 성공했습니다" >&2
        exit 1
    fi
    [[ $(sql sairo_member_runtime isolated-member -c "
        WITH row AS (
            DELETE FROM public.work_share WHERE target_type = 'TASK' AND target_id = 1
            RETURNING target_id)
        SELECT count(*) = 1 FROM row") == t ]]
    [[ $(sql sairo_operator_runtime isolated-operator -c "
        WITH row AS (
            DELETE FROM public.work_assignment_event WHERE target_type = 'TASK' AND target_id = 1
            RETURNING id)
        SELECT count(*) = 1 FROM row") == t ]]
    echo "SQL_PASS V127 work assignment event and share tables and runtime grants"
fi
# Test both the result and the exit status. An interrupted psql may already
# have printed 't' before the connection failed.
expect_sql() {
    local expected=$1 actual
    shift
    actual=$("$@") || return 1
    [[ "$actual" == "$expected" ]]
}
installed_tail=$(migrator -c "
    SELECT count(*) FILTER (WHERE version = '129'),
           count(*) FILTER (WHERE version = '130'),
           count(*) FILTER (WHERE version = '131'),
           count(*) FILTER (WHERE version = '132'),
           count(*) FILTER (WHERE success IS NOT TRUE)
      FROM public.flyway_schema_history")
case "$installed_tail" in
    '0|0|0|0|0'|'0|1|0|0|0'|'0|1|1|0|0'|'0|1|1|1|0') ;;
    *) echo "Unexpected Flyway history through V132" >&2; exit 1 ;;
esac
IFS='|' read -r _ v130_installed v131_installed v132_installed _ <<<"$installed_tail"
if [[ "$v130_installed" == 1 ]]; then
    expect_sql t migrator < "$workdir/verify-v130.sql"
    migrator -c "GRANT UPDATE (decision) ON public.internal_test_office_application TO sairo_member_runtime"
    expect_sql f migrator < "$workdir/verify-v130.sql"
    migrator < "$workdir/apply-v130.sql"
    expect_sql t migrator < "$workdir/verify-v130.sql"
    migrator -c "REVOKE UPDATE (reviewed_at) ON public.internal_test_office_application FROM sairo_operator_runtime"
    expect_sql f migrator < "$workdir/verify-v130.sql"
    migrator < "$workdir/apply-v130.sql"
    expect_sql t migrator < "$workdir/verify-v130.sql"
    expect_sql f sql sairo_member_runtime isolated-member -c "SELECT public.billing_internal_test_office(-1)"
    expect_sql f sql sairo_operator_runtime isolated-operator -c "SELECT public.billing_internal_test_office(-1)"
    if sql sairo_member_runtime isolated-member -c \
        "SELECT 1 FROM public.billing_internal_test_office_event LIMIT 0" >/dev/null 2>&1; then
        echo "V130 exposed the internal test history to the member runtime" >&2
        exit 1
    fi
    migrator < "$workdir/apply-v89.sql"
    expect_sql f migrator -c "SELECT bool_or(has_table_privilege('sairo_member_runtime', t, 'DELETE'))
        FROM unnest(ARRAY['public.application_mail_feedback',
                          'public.application_mail_suppression']) t"
    echo "SQL_PASS V130 internal office admission grants"
fi

if [[ "$v131_installed" == 1 ]]; then
    expect_sql t migrator < "$workdir/verify-v131.sql"
    migrator -c "ALTER TABLE public.visit_customer_link DISABLE TRIGGER sairo_require_visit_link_customer"
    expect_sql f migrator < "$workdir/verify-v131.sql"
    migrator -c "ALTER TABLE public.visit_customer_link ENABLE TRIGGER sairo_require_visit_link_customer"
    expect_sql t migrator < "$workdir/verify-v131.sql"
    echo "SQL_PASS V131 deferred visits require a linked customer before customer links"
fi
if [[ "$v132_installed" == 1 ]]; then
    expect_sql t migrator < "$workdir/verify-v132.sql"
    migrator -c "GRANT UPDATE ON public.import_permission_event TO sairo_member_runtime"
    expect_sql f migrator < "$workdir/verify-v132.sql"
    migrator < "$workdir/apply-v132.sql"
    expect_sql t migrator < "$workdir/verify-v132.sql"
    migrator -c "GRANT SELECT ON public.import_permission_event TO sairo_operator_runtime"
    expect_sql f migrator < "$workdir/verify-v132.sql"
    migrator < "$workdir/apply-v132.sql"
    expect_sql t migrator < "$workdir/verify-v132.sql"
    echo "SQL_PASS V132 append-only import permissions and operator isolation"
fi

property_tail=$(migrator -c "
    SELECT coalesce(string_agg(version, ' ' ORDER BY installed_rank), '')
    FROM public.flyway_schema_history
    WHERE success AND version IN ('133', '134', '135', '136', '137', '138')")
case "$property_tail" in
    ''|'133'|'133 134'|'133 134 135'|'133 134 135 136'|'133 134 135 136 137'|\
    '133 134 135 136 137 138') ;;
    *) echo "Unexpected property bundle history: $property_tail" >&2; exit 1 ;;
esac
[[ -z "$property_tail" || "$v132_installed" == 1 ]]
v134_sql="$workdir/../../src/main/resources/db/migration/V134__match_demand_with_property.sql"
v137_sql="$workdir/../../src/main/resources/db/migration/V137__end_demand_condition_and_keep_area_source.sql"
v138_sql="$workdir/../../src/main/resources/db/migration/V138__index_consultation_revision_parent.sql"
for version in $property_tail; do
    expect_sql t migrator < "$workdir/verify-v$version.sql"
done
property_bundle_items=10
expect_property_bundle_false() {
    local item=$1 rows
    rows=$(migrator < "$workdir/check-property-bundle.sql")
    [[ $(grep -c '|[tf]$' <<<"$rows") == "$property_bundle_items" ]]
    [[ $(grep '|f$' <<<"$rows") == "$item|f" ]]
}
expect_property_bundle_ok() {
    local rows
    rows=$(migrator < "$workdir/check-property-bundle.sql")
    if [[ $(wc -l <<<"$rows") != "$property_bundle_items" ||
          $(grep -c '|t$' <<<"$rows") != "$property_bundle_items" ]]; then
        echo "Property bundle check differs" >&2
        echo "$rows" >&2
        return 1
    fi
}
if [[ "$property_tail" == *138 ]]; then
    expect_property_bundle_ok
    migrator -c "ALTER TABLE public.customer_demand_condition DISABLE TRIGGER customer_demand_condition_office"
    expect_sql f migrator < "$workdir/verify-v134.sql"
    expect_property_bundle_false '트리거 2개 켜짐'
    migrator -c "ALTER TABLE public.customer_demand_condition ENABLE TRIGGER customer_demand_condition_office"
    migrator -c "GRANT EXECUTE ON FUNCTION public.sairo_demand_condition_deleted_changed() TO PUBLIC"
    expect_sql f migrator < "$workdir/verify-v137.sql"
    expect_property_bundle_false '트리거 함수에 PUBLIC 실행 권한 없음'
    migrator -c "REVOKE ALL ON FUNCTION public.sairo_demand_condition_deleted_changed() FROM PUBLIC"
    sql boundary_admin isolated-admin -c "UPDATE pg_catalog.pg_index SET indisvalid = false
        WHERE indexrelid = 'public.ix_property_photo_property_order'::regclass"
    expect_sql f migrator < "$workdir/verify-v133.sql"
    expect_property_bundle_false '색인 10개 유효'
    migrator < "$workdir/build-v133.sql"
    expect_sql t migrator < "$workdir/verify-v133.sql"
    expect_property_bundle_ok
    migrator -c "DROP INDEX public.ix_customer_consultation_revision_consultation"
    expect_sql f migrator < "$workdir/verify-v138.sql"
    expect_property_bundle_false '색인 10개 유효'
    migrator -c "BEGIN; LOCK TABLE public.customer_consultation_revision IN ROW EXCLUSIVE MODE;
        SELECT pg_sleep(20); COMMIT" >/dev/null &
    revision_writer=$!
    for _ in $(seq 1 50); do
        [[ $(migrator -c "SELECT count(*) FROM pg_locks WHERE granted AND mode = 'RowExclusiveLock'
            AND relation = 'public.customer_consultation_revision'::regclass") == 0 ]] || break
        sleep 0.2
    done
    if migrator < "$workdir/build-v138.sql"; then
        echo "V138 online build unexpectedly finished while a writer was open" >&2
        exit 1
    fi
    expect_sql t migrator -c "SELECT NOT indisvalid FROM pg_index
        WHERE indexrelid = 'public.ix_customer_consultation_revision_consultation'::regclass"
    expect_sql f migrator < "$workdir/verify-v138.sql"
    expect_property_bundle_false '색인 10개 유효'
    if { echo 'BEGIN;'; cat "$v138_sql"; echo 'COMMIT;'; } | migrator; then
        echo "V138 migration accepted an invalid index" >&2
        exit 1
    fi
    wait "$revision_writer"
    migrator < "$workdir/build-v138.sql"
    expect_sql t migrator < "$workdir/verify-v138.sql"
    expect_property_bundle_ok

    migrator <<'SQL'
DROP TRIGGER customer_demand_condition_office ON public.customer_demand_condition;
CREATE TRIGGER customer_demand_condition_office
BEFORE INSERT ON public.customer_demand_condition
FOR EACH ROW EXECUTE FUNCTION public.sairo_set_demand_condition_office();
SQL
    expect_sql f migrator < "$workdir/verify-v134.sql"
    migrator -c "DROP TRIGGER customer_demand_condition_office ON public.customer_demand_condition"
    sed -n '/^CREATE TRIGGER customer_demand_condition_office$/,/;$/p' "$v134_sql" | migrator
    expect_sql t migrator < "$workdir/verify-v134.sql"
    migrator <<'SQL'
CREATE OR REPLACE FUNCTION public.sairo_set_demand_condition_office() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$ BEGIN RETURN NEW; END; $$;
SQL
    expect_sql f migrator < "$workdir/verify-v134.sql"
    sed -n '/^CREATE FUNCTION public.sairo_set_demand_condition_office/,/^\$\$;/p' "$v134_sql" |
        sed 's/^CREATE FUNCTION/CREATE OR REPLACE FUNCTION/' | migrator
    expect_sql t migrator < "$workdir/verify-v134.sql"
    migrator <<'SQL'
DROP TRIGGER customer_demand_condition_deleted_role_relation ON public.customer_demand_condition;
CREATE TRIGGER customer_demand_condition_deleted_role_relation
AFTER UPDATE OF ended_at ON public.customer_demand_condition
FOR EACH ROW WHEN (OLD.ended_at IS DISTINCT FROM NEW.ended_at)
EXECUTE FUNCTION public.sairo_demand_condition_deleted_changed();
SQL
    expect_sql f migrator < "$workdir/verify-v137.sql"
    migrator -c "DROP TRIGGER customer_demand_condition_deleted_role_relation
        ON public.customer_demand_condition"
    sed -n '/^CREATE TRIGGER customer_demand_condition_deleted_role_relation$/,/;$/p' "$v137_sql" |
        migrator
    expect_sql t migrator < "$workdir/verify-v137.sql"
    for target in 'customer_demand_condition ck_customer_demand_condition_end' \
        'property ck_property_area_source'; do
        read -r relation constraint <<<"$target"
        definition=$(migrator -c "SELECT pg_get_constraintdef(oid) FROM pg_constraint
            WHERE conrelid = 'public.$relation'::regclass AND conname = '$constraint'")
        migrator -c "ALTER TABLE public.$relation DROP CONSTRAINT $constraint,
            ADD CONSTRAINT $constraint CHECK (true)"
        expect_sql f migrator < "$workdir/verify-v137.sql"
        migrator -c "ALTER TABLE public.$relation DROP CONSTRAINT $constraint,
            ADD CONSTRAINT $constraint $definition"
        expect_sql t migrator < "$workdir/verify-v137.sql"
    done
    migrator -c "REVOKE INSERT ON public.property FROM sairo_member_runtime"
    expect_sql f migrator < "$workdir/verify-v135.sql"
    expect_sql f migrator < "$workdir/verify-v137.sql"
    expect_property_bundle_false '두 역할이 새 열을 씀'
    migrator -c "GRANT INSERT ON public.property TO sairo_member_runtime"
    migrator -c "REVOKE INSERT ON public.customer_demand_condition FROM sairo_operator_runtime"
    expect_sql f migrator < "$workdir/verify-v134.sql"
    expect_sql f migrator < "$workdir/verify-v137.sql"
    expect_property_bundle_false '두 역할이 새 열을 씀'
    migrator -c "GRANT INSERT ON public.customer_demand_condition TO sairo_operator_runtime"
    expect_property_bundle_ok
    for target in '133 ix_property_photo_property_order' '134 ix_customer_demand_region_condition' \
        '136 ix_property_office_building_key' '137 ix_property_offer_property_status' \
        '138 ix_customer_consultation_revision_consultation'; do
        read -r version index <<<"$target"
        migrator -c "DROP INDEX public.$index"
        migrator -c "CREATE INDEX $index ON public.office USING btree (id)"
        sql boundary_admin isolated-admin -c "UPDATE pg_catalog.pg_index SET indisvalid = false
            WHERE indexrelid = 'public.$index'::regclass"
        if result=$(migrator < "$workdir/build-v$version.sql" 2>&1); then
            echo "V$version build accepted an index on another table" >&2
            exit 1
        fi
        [[ "$result" == *"V$version index name belongs to another table: $index"* ]]
        expect_sql t migrator -c "SELECT indrelid = 'public.office'::regclass FROM pg_index
            WHERE indexrelid = 'public.$index'::regclass"
        expect_sql f migrator < "$workdir/verify-v$version.sql"
        migrator -c "DROP INDEX public.$index"
        migrator < "$workdir/build-v$version.sql"
        expect_sql t migrator < "$workdir/verify-v$version.sql"
    done
    expect_property_bundle_ok
    echo "SQL_PASS V133-V138 objects and the post-deploy read check detect each broken state"
fi

import_tail=$(migrator -c "
    SELECT coalesce(string_agg(version, ' ' ORDER BY installed_rank), '')
    FROM public.flyway_schema_history
    WHERE success AND version IN ('139', '140', '141', '142', '143', '144', '145')")
case "$import_tail" in
    ''|'139'|'139 140'|'139 140 141'|'139 140 141 142'|'139 140 141 142 143'|\
    '139 140 141 142 143 144'|'139 140 141 142 143 144 145') ;;
    *) echo "Unexpected import bundle history: $import_tail" >&2; exit 1 ;;
esac
[[ -z "$import_tail" || "$property_tail" == *138 ]]
for version in $import_tail; do
    expect_sql t migrator < "$workdir/verify-v$version.sql"
done
edit_version=$(migrator -c "SELECT version FROM public.flyway_schema_history WHERE success AND version = '146'")
if [[ "$edit_version" == 146 ]]; then
    [[ "$import_tail" == *145 ]]
    expect_sql t migrator < "$workdir/verify-v146.sql"
    migrator -c 'GRANT DELETE ON TABLE public.work_edit_event TO sairo_member_runtime'
    expect_sql f migrator < "$workdir/verify-v146.sql"
    migrator < "$workdir/apply-v146.sql"
    expect_sql t migrator < "$workdir/verify-v146.sql"
    [[ $(sql sairo_member_runtime isolated-member -c "
        INSERT INTO public.work_edit_event (office_id, target_type, target_id, version, actor_membership_id, changed_fields, created_at)
        SELECT office_id, 'CUSTOMER', 1, 2, id, ARRAY['memo'], now()
        FROM public.office_membership ORDER BY id LIMIT 1 RETURNING version") == 2 ]]
    if sql sairo_member_runtime isolated-member -c "DELETE FROM public.work_edit_event"; then
        echo 'V146 member deleted edit history' >&2
        exit 1
    fi
    if migrator < "$workdir/rollback-v146.sql"; then
        echo 'V146 reversal discarded edit history' >&2
        exit 1
    fi
    [[ $(sql sairo_operator_runtime isolated-operator -c "
        DELETE FROM public.work_edit_event WHERE target_type = 'CUSTOMER' AND target_id = 1 RETURNING version") == 2 ]]
    migrator < "$workdir/rollback-v146.sql"
    expect_sql f migrator < "$workdir/verify-v146.sql"
    migrator < "$workdir/../../src/main/resources/db/migration/V146__record_work_edits.sql"
    migrator < "$workdir/apply-v146.sql"
    expect_sql t migrator < "$workdir/verify-v146.sql"
fi
period_version=$(migrator -c "SELECT version FROM public.flyway_schema_history WHERE success AND version = '147'")
if [[ "$period_version" == 147 ]]; then
    expect_sql t migrator < "$workdir/verify-v147.sql"
fi
count_version=$(migrator -c "SELECT version FROM public.flyway_schema_history WHERE success AND version = '148'")
if [[ "$count_version" == 148 ]]; then
    count_sql="$workdir/../../src/main/resources/db/migration/V148__index_active_contract_count.sql"
    count_index=public.ix_contract_active_office_count
    count_history="SELECT md5(string_agg(concat_ws(':', installed_rank, version, script, checksum,
        success), '|' ORDER BY installed_rank)), obj_description('public.flyway_schema_history'::regclass,
        'pg_class') FROM public.flyway_schema_history"
    count_before=$(migrator -c "$count_history")
    expect_sql t migrator < "$workdir/verify-v148.sql"
    count_oid=$(migrator -c "SELECT '$count_index'::regclass::oid")
    refuse_count_build() {
        expect_sql f migrator < "$workdir/verify-v148.sql"
        if { echo 'BEGIN;'; cat "$count_sql"; echo 'COMMIT;'; } | migrator; then
            echo "V148 accepted a conflicting index" >&2
            exit 1
        fi
        if migrator < "$workdir/build-v148.sql"; then
            echo "V148 online build accepted a conflicting index" >&2
            exit 1
        fi
    }

    # A prior V128 build keeps its object and ownership marker, including during a reversal.
    migrator -c "COMMENT ON INDEX $count_index IS 'sairo.v128_list_index_build=isolated'"
    { echo 'BEGIN;'; cat "$count_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/build-v148.sql"
    expect_sql t migrator < "$workdir/verify-v148.sql"
    if migrator < "$workdir/rollback-v148.sql"; then
        echo "V148 removed a pre-existing index" >&2
        exit 1
    fi
    expect_sql t migrator -c "SELECT '$count_index'::regclass::oid = $count_oid
        AND obj_description('$count_index'::regclass, 'pg_class') = 'sairo.v128_list_index_build=isolated'"
    sql boundary_admin isolated-admin -c "UPDATE pg_catalog.pg_index SET indisvalid = false
        WHERE indexrelid = '$count_index'::regclass"
    refuse_count_build
    expect_sql "$count_oid" migrator -c "SELECT '$count_index'::regclass::oid"

    # A failed unmarked concurrent build of the exact definition is recoverable.
    migrator -c "COMMENT ON INDEX $count_index IS NULL"
    migrator < "$workdir/build-v148.sql"
    expect_sql t migrator < "$workdir/verify-v148.sql"
    migrator < "$workdir/rollback-v148.sql"
    expect_sql f migrator < "$workdir/verify-v148.sql"
    expect_sql t migrator < "$workdir/verify-v105.sql"
    if { echo 'BEGIN;'; cat "$count_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V148 committed despite the injected failure" >&2
        exit 1
    fi
    expect_sql t migrator -c "SELECT to_regclass('$count_index') IS NULL"

    for key in 'office (id)' 'contract (office_id)'; do
        migrator -c "CREATE INDEX ix_contract_active_office_count ON public.$key"
        refuse_count_build
        sql boundary_admin isolated-admin -c "UPDATE pg_catalog.pg_index SET indisvalid = false
            WHERE indexrelid = '$count_index'::regclass"
        refuse_count_build
        migrator -c "DROP INDEX $count_index"
    done
    migrator -c "CREATE INDEX ix_count_duplicate ON public.contract (office_id)
        WHERE duplicate_excluded_at IS NULL"
    refuse_count_build
    migrator -c 'DROP INDEX public.ix_count_duplicate'
    { echo 'BEGIN;'; echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
      cat "$count_sql"; echo 'COMMIT;'; } | migrator
    expect_sql t migrator -c "SELECT to_regclass('$count_index') IS NULL"
    migrator < "$workdir/build-v148.sql"
    count_oid=$(migrator -c "SELECT '$count_index'::regclass::oid")
    migrator < "$workdir/build-v148.sql"
    expect_sql "$count_oid" migrator -c "SELECT '$count_index'::regclass::oid"
    expect_sql t migrator < "$workdir/verify-v148.sql"
    expect_sql "$count_before" migrator -c "$count_history"
    echo "ROLLBACK_PASS V148 preserves existing indexes, Flyway history, checksums and grants"
fi
service_version=$(migrator -c "SELECT version FROM public.flyway_schema_history WHERE success AND version = '149'")
if [[ "$service_version" == 149 ]]; then
    [[ "$count_version" == 148 ]]
    expect_sql t migrator < "$workdir/verify-v149.sql"
    # Exercise detection in uncommitted transactions. Keep invoice rows and Flyway history intact.
    reject_service_period_change() {
        {
            echo "BEGIN; SET LOCAL lock_timeout = '3s';"
            printf '%s;\n' "$1"
            cat "$workdir/verify-v149.sql"
            echo 'ROLLBACK;'
        } | expect_sql f migrator
    }
    reject_service_period_change \
        'ALTER TABLE public.billing_invoice ALTER COLUMN service_period_end SET DEFAULT now()'
    reject_service_period_change \
        'ALTER TABLE public.billing_invoice DISABLE TRIGGER billing_guard_first_paid_service_period'
    reject_service_period_change \
        'GRANT REFERENCES (service_period_end) ON public.billing_invoice TO sairo_member_runtime'
    reject_service_period_change \
        'REVOKE UPDATE ON public.billing_invoice FROM sairo_operator_runtime'
    expect_sql t migrator < "$workdir/verify-v149.sql"
    echo "SQL_PASS V149 service period column, trigger and inherited runtime privileges"
fi
schema_through=$(migrator -c "SELECT max(version::int) FROM public.flyway_schema_history WHERE success AND version ~ '^[0-9]+$'")
added_versions=""
declare -A added_migration=() added_steps=()
if (( schema_through >= 149 )); then
    added_plan=$(PGHOST=plan.invalid PGDATABASE=plan bash "$workdir/split-apply.sh" plan "$schema_through")
    while read -r _ kind version script steps; do
        [[ "$kind" == plan ]] || continue
        added_versions+="${added_versions:+ }$version"
        added_migration[$version]=$script
        added_steps[$version]=$steps
    done <<<"$added_plan"
    [[ "$(migrator -c "SELECT coalesce(string_agg(version, ' ' ORDER BY installed_rank), '')
        FROM public.flyway_schema_history WHERE success AND version ~ '^[0-9]+$' AND version::int > 149")" == "$added_versions" ]]
fi
added_rollback() {
    [[ "$(sed -n 3p "$workdir/verify-v$1.sql")" == '-- split-rollback: yes' ]]
}
run_added_steps() {
    local step
    for step in ${added_steps[$1]}; do
        [[ "$step" == none ]] || migrator < "$workdir/$step-v$1.sql" || return 1
    done
}
state_files=$(mktemp -d)
database_state() {
    "${compose[@]}" exec -T -e PGPASSWORD=isolated-admin db pg_dump \
        -h 127.0.0.1 -U boundary_admin -d boundary_test \
        --exclude-table-data=public.shedlock --exclude-table-data=public.system_job_run |
        grep -vE '^\\(un)?restrict ' | awk '/^COPY /{table = $2} {print table "\t" $0} /^\\\.$/{table = ""}' |
        LC_ALL=C sort > "$state_files/$1"
}
same_when_repeated() {
    local attempt settled=false
    for ((attempt = 0; attempt < 5; attempt++)); do
        database_state earlier && database_state before || return 1
        if cmp -s "$state_files/earlier" "$state_files/before"; then settled=true; break; fi
    done
    if [[ $settled != true ]]; then
        echo "The database keeps changing without any step" >&2
        return 1
    fi
    "$@" || return 1
    database_state after || return 1
    cmp -s "$state_files/before" "$state_files/after" && return 0
    diff "$state_files/before" "$state_files/after" | head -n 20 | cut -c1-200 >&2 || true
    return 1
}
run_step() {
    migrator < "$workdir/$1"
}
expect_verified_before_later() {
    local later hidden=""
    for later in $added_versions; do
        if (( later > $1 )) && added_rollback "$later"; then
            hidden+="${hidden:+, }'$later'"
        fi
    done
    {
        echo 'BEGIN;'
        [[ -z "$hidden" ]] || echo "DELETE FROM public.flyway_schema_history WHERE version IN ($hidden);"
        cat "$workdir/verify-v$1.sql"
        echo 'ROLLBACK;'
    } | expect_sql t migrator
}
"${compose[@]}" stop -t 60 member operator
if [[ -n "$added_versions" ]]; then
    migrator -c 'CREATE TABLE public.boundary_repeat_probe (id int)'
    migrator -c 'INSERT INTO public.boundary_repeat_probe VALUES (1)'
    if same_when_repeated migrator -c 'UPDATE public.boundary_repeat_probe SET id = 2'; then
        echo "A first repetition that changes the result was not noticed" >&2
        exit 1
    fi
    migrator -c 'DELETE FROM public.boundary_repeat_probe'
    same_when_repeated migrator -c 'DELETE FROM public.boundary_repeat_probe WHERE id = 1'
    if same_when_repeated migrator -c 'INSERT INTO public.boundary_repeat_probe VALUES (1)'; then
        echo "A step that changes the result when repeated was not noticed" >&2
        exit 1
    fi
    migrator -c 'DROP TABLE public.boundary_repeat_probe'
fi
for version in $added_versions; do
    expect_sql t migrator < "$workdir/verify-v$version.sql"
    if ! same_when_repeated run_added_steps "$version"; then
        echo "The steps of V$version do not give the same result when repeated" >&2
        exit 1
    fi
    for step in ${added_steps[$version]}; do
        [[ "$step" != none ]] || continue
        if ! same_when_repeated run_step "$step-v$version.sql"; then
            echo "The $step step of V$version does not give the same result when repeated alone" >&2
            exit 1
        fi
    done
    expect_sql t migrator < "$workdir/verify-v$version.sql"
done
"${compose[@]}" start member operator
for target in '150 ix_task_source' '151 ix_contract_fee_due' '154 ix_task_office_high_todo'; do
    read -r version index <<<"$target"
    [[ " $added_versions " == *" $version "* ]] || continue
    sql boundary_admin isolated-admin -c "UPDATE pg_catalog.pg_index SET indisvalid = false
        WHERE indexrelid = 'public.$index'::regclass"
    expect_sql f migrator < "$workdir/verify-v$version.sql"
    migrator < "$workdir/build-v$version.sql"
    expect_sql t migrator < "$workdir/verify-v$version.sql"
    table=$(migrator -c "SELECT c.relname FROM pg_index i JOIN pg_class c ON c.oid = i.indrelid WHERE i.indexrelid = 'public.$index'::regclass")
    for other in office "$table"; do
        migrator -c "DROP INDEX public.$index"
        migrator -c "CREATE INDEX $index ON public.$other USING btree (id)"
        sql boundary_admin isolated-admin -c "UPDATE pg_catalog.pg_index SET indisvalid = false
            WHERE indexrelid = 'public.$index'::regclass"
        if result=$(migrator < "$workdir/build-v$version.sql" 2>&1); then
            echo "V$version build accepted another index with its name" >&2
            exit 1
        fi
        [[ "$result" == *"V$version index name belongs to another index: $index"* ]]
        expect_sql t migrator -c "SELECT indrelid = 'public.$other'::regclass AND NOT indisvalid FROM pg_index
            WHERE indexrelid = 'public.$index'::regclass"
    done
    migrator -c "DROP INDEX public.$index"
    migrator < "$workdir/build-v$version.sql"
    expect_sql t migrator < "$workdir/verify-v$version.sql"
done
import_bundle_items=8
expect_import_bundle() {
    local broken=${1:-} rows
    rows=$(migrator < "$workdir/check-import-bundle.sql")
    if [[ $(wc -l <<<"$rows") != "$import_bundle_items" ||
          $(grep -c '|[tf]$' <<<"$rows") != "$import_bundle_items" ||
          $(grep '|f$' <<<"$rows" || true) != "${broken:+$broken|f}" ]]; then
        echo "Import bundle check differs" >&2
        echo "$rows" >&2
        return 1
    fi
}
broken_import_grant() {
    local version=$1 item=$2 change=$3
    migrator -c "$change"
    expect_sql f migrator < "$workdir/verify-v$version.sql"
    expect_import_bundle "$item"
    migrator < "$workdir/apply-v$version.sql"
    expect_sql t migrator < "$workdir/verify-v$version.sql"
    expect_import_bundle
}
reject_bundle_change() {
    local version=$1
    {
        echo "BEGIN; SET LOCAL lock_timeout = '3s';"
        printf '%s;\n' "$2"
        cat "$workdir/verify-v$version.sql"
        echo 'ROLLBACK;'
    } | expect_sql f migrator
}
if [[ "$import_tail" == *145 ]]; then
    v143_sql="$workdir/../../src/main/resources/db/migration/V143__index_import_links_and_contracts.sql"
    expect_import_bundle
    broken_import_grant 139 '' \
        "GRANT UPDATE (status) ON public.bulk_job TO sairo_operator_runtime"
    broken_import_grant 141 '회원 서버가 새 표를 읽고 씀' \
        "REVOKE INSERT ON public.export_audit_event FROM sairo_member_runtime"
    broken_import_grant 142 '운영자 서버가 새 표를 읽고 지우되 만들지 않음' \
        "GRANT INSERT ON public.import_session TO sairo_operator_runtime"
    broken_import_grant 144 '새 표에 PUBLIC 권한 없음' \
        "GRANT REFERENCES ON public.export_schedule TO PUBLIC"
    sql boundary_admin isolated-admin -c "UPDATE pg_catalog.pg_index SET indisvalid = false
        WHERE indexrelid IN ('public.ix_import_record_link_batch'::regclass,
                             'public.uq_export_job_retry'::regclass)"
    expect_sql f migrator < "$workdir/verify-v143.sql"
    expect_sql f migrator < "$workdir/verify-v145.sql"
    expect_import_bundle '색인 23개 유효'
    if { echo 'BEGIN;'; cat "$v143_sql"; echo 'COMMIT;'; } | migrator; then
        echo "V143 migration accepted an invalid index" >&2
        exit 1
    fi
    migrator < "$workdir/build-v143.sql"
    expect_sql t migrator < "$workdir/verify-v143.sql"
    expect_import_bundle '색인 23개 유효'
    migrator < "$workdir/build-v145.sql"
    expect_sql t migrator < "$workdir/verify-v145.sql"
    expect_import_bundle
    for target in '143 ix_contract_fee_contract' '145 uq_export_job_retry'; do
        read -r version index <<<"$target"
        migrator -c "DROP INDEX public.$index"
        migrator -c "CREATE INDEX $index ON public.office USING btree (id)"
        sql boundary_admin isolated-admin -c "UPDATE pg_catalog.pg_index SET indisvalid = false
            WHERE indexrelid = 'public.$index'::regclass"
        if result=$(migrator < "$workdir/build-v$version.sql" 2>&1); then
            echo "V$version build accepted an index on another table" >&2
            exit 1
        fi
        [[ "$result" == *"V$version index name belongs to another table: $index"* ]]
        expect_sql t migrator -c "SELECT indrelid = 'public.office'::regclass FROM pg_index
            WHERE indexrelid = 'public.$index'::regclass"
        migrator -c "DROP INDEX public.$index"
        migrator < "$workdir/build-v$version.sql"
        expect_sql t migrator < "$workdir/verify-v$version.sql"
    done
    reject_bundle_change 145 'ALTER TABLE public.import_upload DROP CONSTRAINT ck_import_upload_owner'
    reject_bundle_change 145 "ALTER TABLE public.export_job DROP CONSTRAINT export_job_status_check,
        ADD CONSTRAINT export_job_status_check CHECK (status <> 'CANCELLED')"
    expect_sql t migrator < "$workdir/verify-v145.sql"
    expect_import_bundle
    echo "SQL_PASS V139-V145 objects and the post-deploy read check detect each broken state"
fi

v128_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '128'")
if [[ "$v128_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v128.sql") == t ]]
    migrator -c 'GRANT TRUNCATE ON TABLE public.mobile_device TO sairo_member_runtime'
    [[ $(migrator < "$workdir/verify-v128.sql") == f ]]
    migrator -c 'REVOKE TRUNCATE ON TABLE public.mobile_device FROM sairo_member_runtime'
    migrator -c 'GRANT SELECT (token_cipher) ON TABLE public.mobile_device TO sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v128.sql") == f ]]
    migrator -c 'REVOKE SELECT (token_cipher) ON TABLE public.mobile_device FROM sairo_operator_runtime'
    migrator -c 'GRANT INSERT ON TABLE public.mobile_device TO sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v128.sql") == f ]]
    migrator -c 'REVOKE INSERT ON TABLE public.mobile_device FROM sairo_operator_runtime'
    [[ $(migrator < "$workdir/verify-v128.sql") == t ]]
    [[ $(sql sairo_member_runtime isolated-member -c "
        WITH row AS (
            INSERT INTO public.mobile_device (user_id, platform, token_hash, token_cipher, app_build)
            SELECT min(id), 'ANDROID', repeat('a', 64), 'smoke', 1
            FROM public.app_user
            RETURNING id)
        SELECT count(*) = 1 FROM row") == t ]]
    [[ $(sql sairo_member_runtime isolated-member -c "
        WITH row AS (
            UPDATE public.mobile_device SET app_build = 2 WHERE token_hash = repeat('a', 64)
            RETURNING id)
        SELECT count(*) = 1 FROM row") == t ]]
    if sql sairo_operator_runtime isolated-operator -c "SELECT token_cipher FROM public.mobile_device"; then
        echo "V128 기기 토큰 암호문이 운영자 런타임에서 조회됐습니다" >&2
        exit 1
    fi
    if sql sairo_operator_runtime isolated-operator -c "UPDATE public.mobile_device SET app_build = 3"; then
        echo "V128 기기 수정이 운영자 런타임에서 성공했습니다" >&2
        exit 1
    fi
    [[ $(sql sairo_operator_runtime isolated-operator -c "
        WITH row AS (
            DELETE FROM public.mobile_device
             WHERE user_id = (SELECT user_id FROM public.mobile_device ORDER BY user_id LIMIT 1)
            RETURNING user_id)
        SELECT count(*) = 1 FROM row") == t ]]
    [[ $(migrator -c "SELECT count(*) FROM public.mobile_device") == 0 ]]
    echo "SQL_PASS V128 mobile device table and runtime grants"
fi
v118_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '118'")
if [[ "$v118_installed" == 1 ]]; then
    v118_sql="$workdir/../../src/main/resources/db/migration/V118__summarize_customer_counts_by_office.sql"
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    read -r sum_office sum_membership < <(migrator -F ' ' -c "
        SELECT office_id, id FROM public.office_membership ORDER BY id LIMIT 1")
    sum_customer=$(sql sairo_member_runtime isolated-member -c "
        INSERT INTO public.customer (office_id, name, phone, managing_membership_id,
            data_source, data_purpose, retention_until)
        VALUES ($sum_office, 'boundary summary probe', '010', $sum_membership,
            'boundary', 'boundary', current_date + 30) RETURNING id" | head -n 1)
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    sql sairo_member_runtime isolated-member -c "
        UPDATE public.customer SET has_role_relation = true WHERE id = $sum_customer" >/dev/null
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    sql sairo_member_runtime isolated-member -c "
        UPDATE public.customer SET name = 'boundary summary probe renamed' WHERE id = $sum_customer" >/dev/null
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    sql sairo_member_runtime isolated-member -c "
        UPDATE public.customer SET deleted_at = now() WHERE id = $sum_customer" >/dev/null
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    sql sairo_member_runtime isolated-member -c "
        UPDATE public.customer SET deleted_at = NULL, has_role_relation = false
        WHERE id = $sum_customer" >/dev/null
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    sql sairo_member_runtime isolated-member -c "
        INSERT INTO public.customer (office_id, name, phone, managing_membership_id,
            data_source, data_purpose, retention_until)
        SELECT $sum_office, 'boundary summary bulk ' || n, '010', $sum_membership,
            'boundary', 'boundary', current_date + 30
        FROM generate_series(1, 2100) AS n" >/dev/null
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    [[ $(migrator -c "SELECT count(*) < 2000 FROM public.customer_summary_delta") == t ]]
    (migrator -c "BEGIN;
        SELECT pg_advisory_xact_lock(hashtextextended('sairo.customer_summary_compact', 0));
        SELECT pg_sleep(8); COMMIT;" >/dev/null) &
    summary_lock_holder=$!
    sleep 2
    summary_started=$SECONDS
    sql sairo_member_runtime isolated-member -c "
        INSERT INTO public.customer (office_id, name, phone, managing_membership_id,
            data_source, data_purpose, retention_until)
        SELECT $sum_office, 'boundary summary locked ' || n, '010', $sum_membership,
            'boundary', 'boundary', current_date + 30
        FROM generate_series(1, 2100) AS n" >/dev/null
    if (( SECONDS - summary_started >= 5 )); then
        echo "요약 병합 잠금을 다른 세션이 쥐고 있을 때 고객 쓰기가 기다렸습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT count(*) >= 2000 FROM public.customer_summary_delta") == t ]]
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    wait "$summary_lock_holder"
    sql sairo_member_runtime isolated-member -c "
        UPDATE public.customer SET name = 'boundary summary probe again' WHERE id = $sum_customer" >/dev/null
    sql sairo_member_runtime isolated-member -c "
        UPDATE public.customer SET deleted_at = now() WHERE id = $sum_customer" >/dev/null
    [[ $(migrator -c "SELECT count(*) < 2000 FROM public.customer_summary_delta") == t ]]
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    echo "SQL_PASS V118 구 런타임 롤의 고객 쓰기가 요약과 일치하고 병합 중 쓰기가 기다리지 않습니다"
    migrator < "$workdir/rollback-v118.sql"
    [[ $(migrator -c "SELECT to_regclass('public.customer_summary_count') IS NULL
        AND NOT EXISTS (SELECT FROM pg_catalog.pg_trigger WHERE NOT tgisinternal
            AND tgname LIKE 'customer_summary%')") == t ]]
    if { echo 'BEGIN;'; cat "$v118_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V118 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT to_regclass('public.customer_summary_count') IS NULL
        AND to_regclass('public.customer_summary_delta') IS NULL
        AND to_regclass('public.customer_summary_state') IS NULL") == t ]]
fi
v117_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '117'")
if [[ "$v117_installed" == 1 ]]; then
    v117_sql="$workdir/../../src/main/resources/db/migration/V117__index_customer_without_role_relation_count.sql"
    [[ $(migrator < "$workdir/verify-v117.sql") == t ]]
    migrator -c 'DROP INDEX public.ix_customer_without_role_relation_count'
    if { echo 'BEGIN;'; cat "$v117_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V117 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator < "$workdir/verify-v117.sql") == f ]]
    [[ $(migrator -c "SELECT to_regclass('public.ix_customer_without_role_relation_count') IS NULL") == t ]]
fi
v116_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '116'")
if [[ "$v116_installed" == 1 ]]; then
    v116_sql="$workdir/../../src/main/resources/db/migration/V116__cover_customer_exact_names_and_open_tasks.sql"
    [[ $(migrator < "$workdir/verify-v116.sql") == t ]]
    migrator -c 'DROP INDEX public.ix_customer_exact_visible_name_trgm, public.ix_task_todo_office_due_cover'
    if { echo 'BEGIN;'; cat "$v116_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V116 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator < "$workdir/verify-v116.sql") == f ]]
    [[ $(migrator -c "SELECT to_regclass('public.ix_customer_exact_visible_name_trgm') IS NULL
        AND to_regclass('public.ix_task_todo_office_due_cover') IS NULL") == t ]]
fi

v115_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '115'")
if [[ "$v115_installed" == 1 ]]; then
    v115_sql="$workdir/../../src/main/resources/db/migration/V115__index_customer_exact_phone_pairs.sql"
    [[ $(migrator < "$workdir/verify-v115.sql") == t ]]
    read -r pair_office pair_membership < <(migrator -F ' ' -c "
        SELECT office_id, id FROM public.office_membership ORDER BY id LIMIT 1")
    pair_customer=$(sql sairo_member_runtime isolated-member -c "
        INSERT INTO public.customer (office_id, name, phone, secondary_phone, managing_membership_id,
            data_source, data_purpose, retention_until)
        VALUES ($pair_office, 'boundary phone pair probe', '0-8-0', '0-8', $pair_membership,
            'boundary', 'boundary', current_date + 30) RETURNING id" | head -n 1)
    [[ $(sql sairo_member_runtime isolated-member -c "
        SELECT array_agg(pair ORDER BY pair) FROM public.customer_exact_phone_pair
        WHERE customer_id = $pair_customer AND office_id = $pair_office AND NOT archived") == '{8,80}' ]]
    sql sairo_member_runtime isolated-member -c "
        UPDATE public.customer SET phone = NULL, secondary_phone = '0-0', deleted_at = now()
        WHERE id = $pair_customer" >/dev/null
    [[ $(sql sairo_member_runtime isolated-member -c "
        SELECT array_agg(pair ORDER BY pair) FROM public.customer_exact_phone_pair
        WHERE customer_id = $pair_customer AND office_id = $pair_office AND archived") == '{0}' ]]
    [[ $(migrator < "$workdir/verify-v115.sql") == t ]]
    migrator < "$workdir/rollback-v115.sql"
    [[ $(migrator -c "SELECT to_regclass('public.customer_exact_phone_pair') IS NULL") == t ]]
    if { echo 'BEGIN;'; cat "$v115_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V115 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT to_regclass('public.customer_exact_phone_pair') IS NULL
        AND NOT EXISTS (SELECT FROM pg_catalog.pg_attribute
            WHERE attrelid = 'public.customer_exact_search_row'::regclass
              AND attname = 'phone_pair_keys' AND NOT attisdropped)") == t ]]
    [[ $(migrator < "$workdir/verify-v110.sql") == t ]]
fi
v114_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '114'")
if [[ "$v114_installed" == 1 ]]; then
    v114_sql="$workdir/../../src/main/resources/db/migration/V114__index_visible_customer_other_role_search.sql"
    [[ $(migrator < "$workdir/verify-v114.sql") == t ]]
    migrator -c 'DROP INDEX public.ix_customer_active_without_role_search'
    [[ $(migrator < "$workdir/verify-v114.sql") == f ]]
    { echo 'BEGIN;'; sed 's/WHERE NOT has_role_relation/WHERE has_role_relation/' "$v114_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v114.sql") == f ]]
    migrator -c 'DROP INDEX public.ix_customer_active_without_role_search'
fi
v113_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '113'")
if [[ "$v113_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v113.sql") == t ]]
    migrator < "$workdir/rollback-v113.sql"
    [[ $(migrator -c "SELECT to_regclass('public.property_active_count') IS NULL") == t ]]
fi
v112_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '112'")
if [[ "$v112_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v112.sql") == t ]]
    migrator < "$workdir/rollback-v112.sql"
    [[ $(migrator -c "SELECT to_regclass('public.ix_customer_exact_merged_scope') IS NULL") == t ]]
fi
v111_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '111'")
if [[ "$v111_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v111.sql") == t ]]
    migrator -c 'DROP INDEX public.ix_customer_office_name_secondary_contact_key'
    [[ $(migrator < "$workdir/verify-v111.sql") == f ]]
fi
v110_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '110'")
if [[ "$v110_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v110.sql") == t ]]
    migrator < "$workdir/rollback-v110.sql"
    [[ $(migrator -c "SELECT to_regclass('public.customer_exact_search_row') IS NULL") == t ]]
fi
v109_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '109'")
if [[ "$v109_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v109.sql") == t ]]
    migrator < "$workdir/rollback-v109.sql"
    [[ $(migrator -c "SELECT to_regclass('public.property_exact_search_row') IS NULL") == t ]]
fi
v107_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '107'")
if [[ "$v107_installed" == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v107.sql") == t ]]
    # V107의 역할 동기화 트리거가 V101의 열을 참조하므로 먼저 제거한다.
    migrator < "$workdir/rollback-v107.sql"
    [[ $(migrator -c "SELECT to_regclass('public.visit_coordination_status_count') IS NULL
        AND to_regclass('public.ix_customer_office_name_contact_key') IS NULL
        AND NOT EXISTS (SELECT FROM pg_catalog.pg_attribute WHERE
            attrelid = 'public.customer_merge_log'::regclass
            AND attname IN ('merged_role_relation', 'merged_office_id')
            AND NOT attisdropped)") == t ]]
fi
if [[ $role_relation_migration == 1 ]]; then
    read -r probe_office probe_membership < <(migrator -F ' ' -c "
        SELECT office_id, id FROM public.office_membership ORDER BY id LIMIT 1")
    probe_customer=$(sql sairo_member_runtime isolated-member -c "
        INSERT INTO public.customer (office_id, name, managing_membership_id, data_source,
            data_purpose, retention_until)
        VALUES ($probe_office, 'boundary role probe', $probe_membership, 'boundary', 'boundary',
            current_date + 30) RETURNING id" | head -n 1)
    role_relation() {
        migrator -c "SELECT has_role_relation FROM public.customer WHERE id = $probe_customer"
    }
    [[ $(role_relation) == f ]]
    probe_condition=$(sql sairo_member_runtime isolated-member -c "
        INSERT INTO public.customer_demand_condition (customer_id, deal_type)
        VALUES ($probe_customer, 'SALE') RETURNING id" | head -n 1)
    [[ $(role_relation) == t ]]
    sql sairo_operator_runtime isolated-operator -c \
        "DELETE FROM public.customer_demand_condition WHERE id = $probe_condition" >/dev/null
    [[ $(role_relation) == f ]]
    [[ $(migrator < "$workdir/verify-v101.sql") == t ]]
    echo "SQL_PASS V101 role relation follows member and operator runtime writes"
    if [[ "$property_tail" == *138 ]]; then
        probe_condition=$(sql sairo_member_runtime isolated-member -c "
            INSERT INTO public.customer_demand_condition (customer_id, deal_type)
            VALUES ($probe_customer, 'SALE') RETURNING id" | head -n 1)
        expect_sql "$probe_office" migrator -c \
            "SELECT office_id FROM public.customer_demand_condition WHERE id = $probe_condition"
        expect_property_bundle_ok
        migrator -c "INSERT INTO public.customer_demand_condition (customer_id, deal_type)
            SELECT $probe_customer, 'SALE' FROM generate_series(1, 2500)"
        migrator -c "UPDATE public.customer_demand_condition SET office_id = NULL
            WHERE customer_id = $probe_customer"
        expect_sql 2501 migrator -c \
            "SELECT count(*) FROM public.customer_demand_condition WHERE office_id IS NULL"
        expect_sql f migrator < "$workdir/verify-v134.sql"
        expect_property_bundle_false '조건의 사무소가 고객과 같음'
        blocked_condition=$(migrator -c "SELECT id FROM public.customer_demand_condition
            WHERE office_id IS NULL ORDER BY id OFFSET 1500 LIMIT 1")
        migrator -c "BEGIN; SELECT id FROM public.customer_demand_condition
            WHERE id = $blocked_condition FOR UPDATE; SELECT pg_sleep(20); COMMIT" >/dev/null &
        condition_holder=$!
        for _ in $(seq 1 50); do
            [[ $(migrator -c "SELECT count(*) FROM pg_locks WHERE granted AND mode = 'RowShareLock'
                AND relation = 'public.customer_demand_condition'::regclass") == 0 ]] || break
            sleep 0.2
        done
        if migrator < "$workdir/build-v134.sql"; then
            echo "V134 online fill unexpectedly finished while a row was locked" >&2
            exit 1
        fi
        expect_sql 1501 migrator -c \
            "SELECT count(*) FROM public.customer_demand_condition WHERE office_id IS NULL"
        filled_through=$(migrator -c "SELECT min(id) - 1 FROM public.customer_demand_condition
            WHERE office_id IS NULL")
        filled_rows="SELECT count(*), md5(string_agg(id || ':' || xmin::text, ',' ORDER BY id))
            FROM public.customer_demand_condition
            WHERE customer_id = $probe_customer AND id <= $filled_through"
        filled_before=$(migrator -c "$filled_rows")
        [[ "$filled_before" == '1000|'* ]]
        wait "$condition_holder"
        migrator < "$workdir/build-v134.sql"
        expect_sql t migrator < "$workdir/verify-v134.sql"
        expect_sql "$filled_before" migrator -c "$filled_rows"
        migrator -c "DELETE FROM public.customer_demand_condition
            WHERE customer_id = $probe_customer AND id <> $probe_condition"
        expect_property_bundle_ok
        sql sairo_member_runtime isolated-member -c "
            UPDATE public.customer_demand_condition SET deleted_at = now() WHERE id = $probe_condition"
        [[ $(role_relation) == f ]]
        expect_sql t migrator < "$workdir/verify-v101.sql"
        expect_property_bundle_false '스위치가 꺼진 동안 끝내거나 삭제한 조건 없음'
        migrator -c "UPDATE public.customer SET has_role_relation = true WHERE id = $probe_customer"
        expect_sql f migrator < "$workdir/verify-v101.sql"
        migrator < "$workdir/backfill-v101.sql"
        [[ $(role_relation) == f ]]
        expect_sql t migrator < "$workdir/verify-v101.sql"
        migrator -c "DELETE FROM public.customer_demand_condition WHERE id = $probe_condition"
        expect_property_bundle_ok
        echo "SQL_PASS V134 and V137 resume the office fill and ignore deleted conditions in the role relation"
    fi
    migrator < "$workdir/rollback-v101.sql"
    [[ $(migrator -c "
        SELECT count(*) FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'customer'
          AND column_name = 'has_role_relation'") == 0 ]]
    { echo 'BEGIN;'; cat "$workdir/../../src/main/resources/db/migration/V101__track_customer_role_relation.sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v101.sql") == t ]]
    if [[ "$property_tail" == *137* ]]; then
        expect_sql f migrator < "$workdir/verify-v137.sql"
        sed -n '/^CREATE OR REPLACE FUNCTION public.sairo_sync_customer_role_relation/,/^\$\$;/p' \
            "$v137_sql" | migrator
        expect_sql t migrator < "$workdir/verify-v137.sql"
    fi
    echo "ROLLBACK_PASS V101 rollback removes the column and reapplying restores verified values"
else
    echo "SQL_SKIP V101 is not present in this image"
fi

if [[ $(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '103'") == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v103.sql") == t ]]
    migrator < "$workdir/rollback-v103.sql"
    [[ $(migrator -c "SELECT to_regclass('public.ix_customer_office_visible_cover') IS NULL") == t ]]
    v103_sql="$workdir/../../src/main/resources/db/migration/V103__cover_customer_office_keyword_scan.sql"
    v103_err=$(mktemp)
    sql sairo_member_runtime isolated-member -c \
        "BEGIN; LOCK TABLE public.customer IN ROW EXCLUSIVE MODE; SELECT pg_sleep(8); COMMIT;" >/dev/null &
    v103_holder=$!
    for _ in $(seq 1 60); do
        [[ $(migrator -c "
            SELECT count(*) FROM pg_catalog.pg_locks l
            WHERE l.relation = 'public.customer'::regclass AND l.mode = 'RowExclusiveLock'
              AND l.granted AND l.pid <> pg_backend_pid()") != 0 ]] && break
        sleep 0.5
    done
    if { echo 'BEGIN;'; cat "$v103_sql"; echo 'COMMIT;'; } | migrator 2>"$v103_err"; then
        echo "V103 must stop at its lock timeout while a customer writer holds the table" >&2
        exit 1
    fi
    grep -q 'lock timeout' "$v103_err"
    wait "$v103_holder"
    rm -f "$v103_err"
    [[ $(migrator -c "SELECT to_regclass('public.ix_customer_office_visible_cover') IS NULL") == t ]]
    echo "LOCK_PASS V103 stops at its 3s lock timeout behind a customer writer and leaves no index"
    { echo 'BEGIN;'; cat "$v103_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v103.sql") == t ]]
    echo "ROLLBACK_PASS V103 rollback drops only the cover index and reapplying restores it"
else
    echo "SQL_SKIP V103 is not present in this image"
fi

if [[ $(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '104'") == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v104.sql") == t ]]
    migrator < "$workdir/rollback-v104.sql"
    [[ $(migrator -c "SELECT to_regclass('public.ix_visit_schedule_item_office_start') IS NULL
        AND to_regclass('public.ix_contract_office_lease_end_open') IS NULL
        AND to_regclass('public.ix_visit_request_office_open') IS NULL") == t ]]
    v104_sql="$workdir/../../src/main/resources/db/migration/V104__index_home_visit_and_lease_scans.sql"
    v104_err=$(mktemp)
    sql sairo_member_runtime isolated-member -c \
        "BEGIN; LOCK TABLE public.contract IN ROW EXCLUSIVE MODE; SELECT pg_sleep(8); COMMIT;" >/dev/null &
    v104_holder=$!
    for _ in $(seq 1 60); do
        [[ $(migrator -c "
            SELECT count(*) FROM pg_catalog.pg_locks l
            WHERE l.relation = 'public.contract'::regclass AND l.mode = 'RowExclusiveLock'
              AND l.granted AND l.pid <> pg_backend_pid()") != 0 ]] && break
        sleep 0.5
    done
    if { echo 'BEGIN;'; cat "$v104_sql"; echo 'COMMIT;'; } | migrator 2>"$v104_err"; then
        echo "V104 must stop at its lock timeout while a contract writer holds the table" >&2
        exit 1
    fi
    grep -q 'lock timeout' "$v104_err"
    wait "$v104_holder"
    rm -f "$v104_err"
    [[ $(migrator -c "SELECT to_regclass('public.ix_visit_schedule_item_office_start') IS NULL
        AND to_regclass('public.ix_contract_office_lease_end_open') IS NULL
        AND to_regclass('public.ix_visit_request_office_open') IS NULL") == t ]]
    echo "LOCK_PASS V104 stops at its 3s lock timeout behind a contract writer and leaves no index"
    { echo 'BEGIN;'; cat "$v104_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v104.sql") == t ]]
    echo "ROLLBACK_PASS V104 rollback drops only the home indexes and reapplying restores them"
else
    echo "SQL_SKIP V104 is not present in this image"
fi

if [[ $(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '105'") == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v105.sql") == t ]]
    read -r merge_office merge_membership < <(migrator -F ' ' -c "
        SELECT office_id, id FROM public.office_membership ORDER BY id LIMIT 1")
    merge_customer() {
        sql sairo_member_runtime isolated-member -c "
            INSERT INTO public.customer (office_id, name, managing_membership_id, data_source,
                data_purpose, retention_until)
            VALUES ($merge_office, 'boundary merge probe', $merge_membership, 'boundary', 'boundary',
                current_date + 30) RETURNING id" | head -n 1
    }
    merge_primary=$(merge_customer)
    merge_merged=$(merge_customer)
    merge_log=$(sql sairo_member_runtime isolated-member -c "
        INSERT INTO public.customer_merge_log (primary_customer_id, merged_customer_id,
            executed_by_membership_id)
        VALUES ($merge_primary, $merge_merged, $merge_membership) RETURNING id" | head -n 1)
    [[ $(migrator -c "SELECT office_id FROM public.customer_merge_log WHERE id = $merge_log") == "$merge_office" ]]
    migrator -c "DELETE FROM public.customer_merge_log WHERE id = $merge_log" >/dev/null
    echo "SQL_PASS V105 merge log office follows the primary customer for member runtime writes"
    migrator < "$workdir/rollback-v105.sql"
    [[ $(migrator -c "SELECT to_regclass('public.ix_customer_merge_log_office_primary') IS NULL
        AND to_regclass('public.ix_contract_office_created_active') IS NULL
        AND NOT EXISTS (
            SELECT FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name = 'customer_merge_log'
              AND column_name = 'office_id')") == t ]]
    v105_sql="$workdir/../../src/main/resources/db/migration/V105__scope_merge_log_and_contract_list_by_office.sql"
    v105_err=$(mktemp)
    sql sairo_member_runtime isolated-member -c \
        "BEGIN; LOCK TABLE public.customer IN ROW EXCLUSIVE MODE; SELECT pg_sleep(8); COMMIT;" >/dev/null &
    v105_holder=$!
    for _ in $(seq 1 60); do
        [[ $(migrator -c "
            SELECT count(*) FROM pg_catalog.pg_locks l
            WHERE l.relation = 'public.customer'::regclass AND l.mode = 'RowExclusiveLock'
              AND l.granted AND l.pid <> pg_backend_pid()") != 0 ]] && break
        sleep 0.5
    done
    if { echo 'BEGIN;'; cat "$v105_sql"; echo 'COMMIT;'; } | migrator 2>"$v105_err"; then
        echo "V105 must stop at its lock timeout while a customer writer holds the table" >&2
        exit 1
    fi
    grep -q 'lock timeout' "$v105_err"
    wait "$v105_holder"
    rm -f "$v105_err"
    [[ $(migrator -c "SELECT NOT EXISTS (
            SELECT FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name = 'customer_merge_log'
              AND column_name = 'office_id')") == t ]]
    echo "LOCK_PASS V105 stops at its 3s lock timeout behind a customer writer and leaves no column"
    { echo 'BEGIN;'; cat "$v105_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v105.sql") == t ]]
    echo "ROLLBACK_PASS V105 rollback drops the merge log office scope and reapplying restores it"
else
    echo "SQL_SKIP V105 is not present in this image"
fi

if [[ $(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '106'") == 1 ]]; then
    [[ $(migrator < "$workdir/verify-v106.sql") == t ]]
    migrator < "$workdir/rollback-v106.sql"
    [[ $(migrator -c "SELECT to_regclass('public.ix_visit_schedule_item_office_start_id') IS NULL
        AND to_regclass('public.ix_visit_coordination_id_scope') IS NULL
        AND to_regclass('public.ix_visit_coordination_office_cancelled') IS NULL") == t ]]
    v106_sql="$workdir/../../src/main/resources/db/migration/V106__cover_home_today_visit_count.sql"
    v106_err=$(mktemp)
    sql sairo_member_runtime isolated-member -c \
        "BEGIN; LOCK TABLE public.visit_coordination IN ROW EXCLUSIVE MODE; SELECT pg_sleep(8); COMMIT;" >/dev/null &
    v106_holder=$!
    for _ in $(seq 1 60); do
        [[ $(migrator -c "
            SELECT count(*) FROM pg_catalog.pg_locks l
            WHERE l.relation = 'public.visit_coordination'::regclass AND l.mode = 'RowExclusiveLock'
              AND l.granted AND l.pid <> pg_backend_pid()") != 0 ]] && break
        sleep 0.5
    done
    if { echo 'BEGIN;'; cat "$v106_sql"; echo 'COMMIT;'; } | migrator 2>"$v106_err"; then
        echo "V106 must stop at its lock timeout while a visit coordination writer holds the table" >&2
        exit 1
    fi
    grep -q 'lock timeout' "$v106_err"
    wait "$v106_holder"
    rm -f "$v106_err"
    [[ $(migrator -c "SELECT to_regclass('public.ix_visit_schedule_item_office_start_id') IS NULL
        AND to_regclass('public.ix_visit_coordination_id_scope') IS NULL
        AND to_regclass('public.ix_visit_coordination_office_cancelled') IS NULL") == t ]]
    echo "LOCK_PASS V106 stops at its 3s lock timeout behind a visit coordination writer and leaves no index"
    { echo 'BEGIN;'; cat "$v106_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v106.sql") == t ]]
    echo "ROLLBACK_PASS V106 rollback drops only the home visit count indexes and reapplying restores them"
else
    echo "SQL_SKIP V106 is not present in this image"
fi

if [[ "$v107_installed" == 1 ]]; then
    v107_sql="$workdir/../../src/main/resources/db/migration/V107__keep_merge_role_and_coordination_status_counts.sql"
    { echo 'BEGIN;'; cat "$v107_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v107.sql"
    [[ $(migrator < "$workdir/verify-v107.sql") == t ]]
    echo "ROLLBACK_PASS V107 derived data rebuilt from the original rows and runtime grants restored"
else
    echo "SQL_SKIP V107 is not present in this image"
fi

if [[ "$v109_installed" == 1 ]]; then
    v109_sql="$workdir/../../src/main/resources/db/migration/V109__cover_exact_property_search_and_customer_preview.sql"
    { echo 'BEGIN;'; cat "$v109_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v109.sql"
    [[ $(migrator < "$workdir/verify-v109.sql") == t ]]
    echo "ROLLBACK_PASS V109 property rows and preview index rebuilt with runtime grants"
fi

if [[ "$v110_installed" == 1 ]]; then
    v110_sql="$workdir/../../src/main/resources/db/migration/V110__project_customer_one_digit_exact_search.sql"
    { echo 'BEGIN;'; cat "$v110_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v110.sql"
    [[ $(migrator < "$workdir/verify-v110.sql") == t ]]
    echo "ROLLBACK_PASS V110 고객 검색 자료 재구성과 권한 복구"
fi

if [[ "$v111_installed" == 1 ]]; then
    v111_sql="$workdir/../../src/main/resources/db/migration/V111__index_customer_secondary_contact_match.sql"
    { echo 'BEGIN;'; cat "$v111_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v111.sql") == t ]]
    echo "ROLLBACK_PASS V111 고객 보조 연락처 색인 재구성"
fi
if [[ "$v112_installed" == 1 ]]; then
    v112_sql="$workdir/../../src/main/resources/db/migration/V112__separate_customer_exact_merge_members.sql"
    { echo 'BEGIN;'; cat "$v112_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v112.sql") == t ]]
    echo "ROLLBACK_PASS V112 고객 병합 검색 표식과 색인 재구성"
fi
if [[ "$v113_installed" == 1 ]]; then
    v113_sql="$workdir/../../src/main/resources/db/migration/V113__count_active_properties_by_office.sql"
    { echo 'BEGIN;'; cat "$v113_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v113.sql"
    [[ $(migrator < "$workdir/verify-v113.sql") == t ]]
    echo "ROLLBACK_PASS V113 활성 매물 건수 재구성과 조회 권한 복구"
fi
if [[ "$v114_installed" == 1 ]]; then
    { echo 'BEGIN;'; cat "$v114_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v114.sql") == t ]]
    echo "ROLLBACK_PASS V114 역할 없는 활성 고객 검색 색인 재구성"
fi
if [[ "$v115_installed" == 1 ]]; then
    { echo 'BEGIN;'; echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';";
        cat "$v115_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator -c "SELECT count(*) > 1 FROM public.customer_exact_search_row
        WHERE phone_pair_keys IS NULL") == t ]]
    migrator -c "SELECT public.sairo_customer_exact_phone_pair_backfill(NULL, 1)" >/dev/null
    [[ $(migrator -c "SELECT EXISTS (SELECT FROM public.customer_exact_search_row
        WHERE phone_pair_keys IS NULL)") == t ]]
    migrator < "$workdir/backfill-v115.sql"
    migrator < "$workdir/apply-v115.sql"
    [[ $(migrator < "$workdir/verify-v115.sql") == t ]]
    [[ $(migrator -c "SELECT array_agg(pair ORDER BY pair) FROM public.customer_exact_phone_pair
        WHERE customer_id = $pair_customer AND office_id = $pair_office AND archived") == '{0}' ]]
    echo "ROLLBACK_PASS V115 연락처 조각 실패 원복 및 재구성"
fi

if [[ "$v116_installed" == 1 ]]; then
    { echo 'BEGIN;'; echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
      cat "$v116_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v116.sql") == f ]]
    if migrator -c 'CREATE UNIQUE INDEX CONCURRENTLY ix_customer_exact_visible_name_trgm
        ON public.customer_exact_search_row ((1))'; then
        echo "V116 재개 시험에 무효 색인을 만들지 못했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT NOT indisvalid FROM pg_index
        WHERE indexrelid=to_regclass('public.ix_customer_exact_visible_name_trgm')") == t ]]
    migrator < "$workdir/build-v116.sql"
    migrator < "$workdir/build-v116.sql"
    [[ $(migrator < "$workdir/verify-v116.sql") == t ]]
    echo "ROLLBACK_PASS V116 실패 원복, 무효 색인 정리 및 동시 색인 재구성이 통과했습니다"
fi

if [[ "$v117_installed" == 1 ]]; then
    { echo 'BEGIN;'; echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
      cat "$v117_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v117.sql") == f ]]
    if migrator -c 'CREATE UNIQUE INDEX CONCURRENTLY ix_customer_without_role_relation_count
        ON public.customer ((1))'; then
        echo "V117 재개 시험에 무효 색인을 만들지 못했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT NOT indisvalid FROM pg_index
        WHERE indexrelid=to_regclass('public.ix_customer_without_role_relation_count')") == t ]]
    migrator < "$workdir/build-v117.sql"
    migrator < "$workdir/build-v117.sql"
    [[ $(migrator < "$workdir/verify-v117.sql") == t ]]
    echo "ROLLBACK_PASS V117 실패 원복, 무효 색인 정리 및 동시 색인 재구성이 통과했습니다"
fi
if [[ "$v118_installed" == 1 ]]; then
    { echo 'BEGIN;'; cat "$v118_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v118.sql"
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    migrator -c "UPDATE public.customer_summary_state SET valid = false"
    [[ $(migrator < "$workdir/verify-v118.sql") == f ]]
    migrator -c "UPDATE public.customer_summary_state SET valid = true"
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    echo "ROLLBACK_PASS V118 고객 요약 재구성, 조회 권한 복구 및 무효 표시 검증"
fi
if [[ "$v119_installed" == 1 ]]; then
    { echo 'BEGIN;'; echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
      cat "$v119_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v119.sql") == f ]]
    if migrator -c 'CREATE UNIQUE INDEX CONCURRENTLY ix_customer_office_created_active
        ON public.customer ((1))'; then
        echo "V119 재개 시험에 무효 색인을 만들지 못했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT NOT indisvalid FROM pg_index
        WHERE indexrelid=to_regclass('public.ix_customer_office_created_active')") == t ]]
    migrator < "$workdir/build-v119.sql"
    migrator < "$workdir/build-v119.sql"
    [[ $(migrator < "$workdir/verify-v119.sql") == t ]]
    migrator -c "DROP INDEX public.ix_customer_office_created_active"
    migrator -c "CREATE INDEX ix_customer_office_created_active
        ON public.customer (office_id, created_at ASC, id DESC) WHERE deleted_at IS NULL"
    [[ $(migrator -c "SELECT indisvalid FROM pg_index
        WHERE indexrelid=to_regclass('public.ix_customer_office_created_active')") == t ]]
    [[ $(migrator < "$workdir/verify-v119.sql") == f ]]
    migrator -c "DROP INDEX public.ix_customer_office_created_active"
    migrator < "$workdir/build-v119.sql"
    [[ $(migrator < "$workdir/verify-v119.sql") == t ]]
    migrator -c "SELECT public.sairo_customer_summary_compact(true)" >/dev/null
    migrator -c "INSERT INTO public.customer (office_id, name, phone, managing_membership_id,
        data_source, data_purpose, retention_until)
        SELECT office_id, 'summary compact probe ' || n, '010', managing_membership_id,
            'boundary', 'boundary', current_date + 30
        FROM public.customer, generate_series(1, 1500) AS n
        WHERE id = (SELECT min(id) FROM public.customer WHERE deleted_at IS NULL)" >/dev/null
    [[ $(migrator -c "SELECT count(*) > 0 FROM public.customer_summary_delta") == t ]]
    [[ $(migrator < "$workdir/compact-customer-summary.sql" | tail -1) == t ]]
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    migrator < "$workdir/rollback-v119.sql"
    [[ $(migrator < "$workdir/verify-v119.sql") == f ]]
    [[ $(migrator < "$workdir/verify-v118.sql") == t ]]
    [[ $(migrator -c "SELECT count(*) = 0 FROM pg_catalog.pg_class WHERE relname IN (
        'ix_customer_office_created_active', 'ix_customer_office_created_archived',
        'ix_property_office_created_active', 'ix_property_office_created_archived',
        'ix_customer_office_updated_cover')") == t ]]
    { echo 'BEGIN;'; echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
      cat "$v119_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/build-v119.sql"
    [[ $(migrator < "$workdir/verify-v119.sql") == t ]]
    echo "ROLLBACK_PASS V119 되돌리기 SQL이 색인 5개를 지우고 V118 합산 함수를 복원한 뒤 다시 적용됩니다"
    echo "ROLLBACK_PASS V119 실패 원복, 무효 색인 정리, 정의가 다른 유효 색인 거부 및 동시 색인 재구성이 통과했습니다"
fi
if [[ "$v121_installed" == 1 ]]; then
    { echo 'BEGIN;'; echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
      cat "$v121_sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v121.sql") == f ]]
    migrator -c "INSERT INTO public.office (name, entity_type, registration_authority,
        real_estate_license_number, business_registration_number, representative_name,
        representative_phone, address)
        SELECT 'v121 duplicate probe', entity_type, 'v121 probe authority', 'V121-PROBE',
            business_registration_number, representative_name, representative_phone, address
        FROM public.office ORDER BY id LIMIT 1"
    if migrator -c 'CREATE UNIQUE INDEX CONCURRENTLY ix_office_search_business_number
        ON public.office (business_registration_number)'; then
        echo "V121 재개 시험에 무효 색인을 만들지 못했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT NOT indisvalid FROM pg_index
        WHERE indexrelid=to_regclass('public.ix_office_search_business_number')") == t ]]
    migrator -c "DELETE FROM public.office WHERE real_estate_license_number = 'V121-PROBE'"
    migrator < "$workdir/build-v121.sql"
    migrator < "$workdir/build-v121.sql"
    [[ $(migrator < "$workdir/verify-v121.sql") == t ]]
    migrator -c "DROP INDEX public.ix_office_search_license_number"
    migrator -c "CREATE INDEX ix_office_search_license_number
        ON public.office (real_estate_license_number)"
    [[ $(migrator < "$workdir/verify-v121.sql") == f ]]
    migrator -c "DROP INDEX public.ix_office_search_license_number"
    migrator < "$workdir/build-v121.sql"
    [[ $(migrator < "$workdir/verify-v121.sql") == t ]]
    migrator < "$workdir/rollback-v121.sql"
    [[ $(migrator < "$workdir/verify-v121.sql") == f ]]
    [[ $(migrator -c "SELECT count(*) = 0 FROM pg_catalog.pg_class WHERE relname IN (
        'ix_office_search_name_trgm', 'ix_office_search_business_number',
        'ix_office_search_license_number')") == t ]]
    { echo 'BEGIN;'; echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
      cat "$v121_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/build-v121.sql"
    [[ $(migrator < "$workdir/verify-v121.sql") == t ]]
    echo "ROLLBACK_PASS V121 되돌리기 SQL이 사무소 검색 색인 3개를 지운 뒤 다시 적용됩니다"
    echo "ROLLBACK_PASS V121 실패 원복, 무효 색인 정리, 정의가 다른 유효 색인 거부 및 동시 색인 재구성이 통과했습니다"
fi
if [[ "$v122_installed" == 1 ]]; then
    v122_sql="$workdir/../../src/main/resources/db/migration/V122__record_legal_notice_confirmations.sql"
    migrator < "$workdir/rollback-v122.sql"
    [[ $(migrator < "$workdir/verify-v122.sql") == f ]]
    [[ $(migrator -c "SELECT to_regclass('public.legal_notice_confirmation') IS NULL
        AND to_regprocedure('public.legal_notice_confirmation_guard()') IS NULL") == t ]]
    if { echo 'BEGIN;'; cat "$v122_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V122 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT to_regclass('public.legal_notice_confirmation') IS NULL") == t ]]
    { echo 'BEGIN;'; cat "$v122_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v122.sql"
    [[ $(migrator < "$workdir/verify-v122.sql") == t ]]
    echo "ROLLBACK_PASS V122 되돌리기 SQL이 확인 기록 표를 지운 뒤 다시 적용됩니다"
fi
# Refusal probes run in a transaction that never commits the fixture, even
# when an inadvertently weakened guard lets a reversal proceed.
expect_tail_refusal() {
    local version=$1 expected=$2 result
    if result=$({
        echo 'BEGIN;'
        cat
        sed -e '/^BEGIN;$/d' -e 's/^COMMIT;$/ROLLBACK;/' "$workdir/rollback-v$version.sql"
    } | migrator 2>&1); then
        echo "V$version reversal unexpectedly accepted protected data" >&2
        exit 1
    fi
    if [[ "$result" != *"$expected"* ]]; then
        echo "V$version reversal failed before the protected data guard" >&2
        if [[ "$result" =~ (constraint|relation|column)[[:space:]]+\"([a-z_0-9]+)\" ]]; then
            echo "V$version fixture object: ${BASH_REMATCH[2]}" >&2
        fi
        exit 1
    fi
    expect_verified_before_later "$version"
    echo "ROLLBACK_GUARD_PASS V$version protected data preserved"
}
property_source() {
    printf '%s\n' "$workdir"/../../src/main/resources/db/migration/V"$1"__*.sql
}
property_columns_absent="SELECT NOT EXISTS (
    SELECT FROM information_schema.columns WHERE table_schema = 'public' AND (
        (table_name = 'customer_demand_condition' AND column_name IN ('office_id', 'ended_at',
            'end_reason', 'ended_by_membership_id', 'deleted_at', 'deleted_by_membership_id'))
        OR (table_name = 'property' AND column_name IN ('building_name', 'area_source',
            'area_source_date', 'area_source_basis'))))
    AND to_regclass('public.ix_property_photo_property_order') IS NULL
    AND to_regclass('public.ix_customer_demand_region_condition') IS NULL
    AND to_regclass('public.ix_property_office_listed_updated') IS NULL
    AND to_regclass('public.ix_property_office_name_active') IS NULL
    AND to_regclass('public.ix_property_office_name_archived') IS NULL
    AND to_regclass('public.ix_property_office_building_key') IS NULL
    AND to_regclass('public.ix_property_offer_property_status') IS NULL
    AND to_regclass('public.ix_customer_consultation_revision_consultation') IS NULL
    AND to_regprocedure('public.sairo_set_demand_condition_office()') IS NULL
    AND to_regprocedure('public.sairo_demand_condition_deleted_changed()') IS NULL"
import_actor="FROM public.office_membership WHERE role = 'OWNER' AND status = 'APPROVED'
    ORDER BY id LIMIT 1"
import_probe() {
    case "$1" in
        139) echo "INSERT INTO public.bulk_job (office_id, kind, created_by_membership_id,
                 run_by_membership_id, run_by_role, total_count, created_at, updated_at)
             SELECT office_id, 'PROPERTY_ACTIVATE', id, id, 'OWNER', 1, now(), now() $import_actor;" ;;
        140) echo "INSERT INTO public.import_batch (office_id, uploaded_by_membership_id, source_system,
                 target_type, file_object_key, file_name, row_count, status, run_heartbeat_at)
             SELECT office_id, id, 'boundary', 'CUSTOMER', 'boundary/probe', 'probe.csv', 1,
                 'EXECUTING', now() $import_actor;" ;;
        141) echo "INSERT INTO public.export_job (office_id, created_by_membership_id, scope, table_codes,
                 status, created_at, file_expires_at)
             SELECT office_id, id, 'TABLES', '[\"PROPERTY\"]'::jsonb, 'CANCELLED', now(),
                 now() + interval '24 hours' $import_actor;" ;;
        142) echo "INSERT INTO public.import_session (office_id, created_by_membership_id, created_at,
                 updated_at)
             SELECT office_id, id, now(), now() $import_actor;" ;;
        144) echo "INSERT INTO public.export_schedule (office_id, enabled, frequency, table_codes,
                 scheduled_by_membership_id, stopped_reason, version, created_at, updated_at)
             SELECT office_id, false, 'MONTHLY', '[\"PROPERTY\"]'::jsonb, id, 'OWNER_STOPPED', 0, now(),
                 now() $import_actor;" ;;
        145) echo "INSERT INTO public.import_upload (kind, subject_id, user_id, file_name, file_size,
                 file_sha256, part_bytes, part_count, created_at, updated_at)
             VALUES ('CONTRACT_DOCUMENT', 1, 1, 'probe.pdf', 1, repeat('a', 64), 1, 1, now(), now());" ;;
    esac
}
declare -A import_guard=(
    [139]='V139 bulk job history exists'
    [140]='V140 running import exists'
    [141]='V141 export history exists'
    [142]='V142 import session, contract or correction data exists'
    [144]='V144 export schedule data exists'
    [145]='V145 document upload exists'
)
import_absent="SELECT NOT EXISTS (
    SELECT FROM information_schema.columns WHERE table_schema = 'public' AND (
        (table_name = 'import_batch' AND (column_name LIKE 'run\\_%'
            OR column_name IN ('session_id', 'assignee_membership_id', 'corrected_version',
                'correction_base_version')))
        OR (table_name = 'export_job' AND column_name IN ('period_from', 'period_to', 'retry_of_id',
            'recheck_permission', 'run_token', 'worked_at', 'completed_at', 'scheduled_for'))
        OR (table_name = 'contract' AND column_name = 'imported')
        OR (table_name = 'import_record_link' AND column_name = 'saved_values')))
    AND NOT EXISTS (SELECT FROM unnest(ARRAY['bulk_job', 'bulk_job_item', 'export_audit_event',
        'import_session', 'import_upload', 'import_upload_part', 'export_schedule',
        'ix_import_record_link_batch', 'ix_import_batch_executing', 'ix_import_batch_session',
        'ix_contract_previous', 'ix_contract_duplicate_of', 'ix_contract_followup_task_contract',
        'ix_contract_fee_contract', 'uq_export_job_retry', 'uq_export_job_schedule']) AS name
        WHERE to_regclass('public.' || name) IS NOT NULL)
    AND NOT EXISTS (SELECT FROM pg_constraint
        WHERE conname IN ('export_job_status_check', 'notification_notification_type_check')
          AND pg_get_constraintdef(oid) ~ 'CANCELLED|EXPORT_SCHEDULE')"
for version in $(tr ' ' '\n' <<<"$added_versions" | sort -rn); do
    if added_rollback "$version"; then
        migrator < "$workdir/rollback-v$version.sql"
        expect_sql f migrator < "$workdir/verify-v$version.sql"
    fi
done
if [[ -n "$added_versions" && "$import_tail" == *145 ]]; then
    expect_verified_before_later 145
fi
for version in $(tr ' ' '\n' <<<"$import_tail" | sort -rn); do
    if [[ "$version" != 143 ]]; then
        expect_tail_refusal "$version" "${import_guard[$version]}" < <(import_probe "$version")
    fi
    migrator < "$workdir/rollback-v$version.sql"
    expect_sql f migrator < "$workdir/verify-v$version.sql"
done
if [[ -n "$import_tail" ]]; then
    expect_sql t migrator -c "$import_absent"
    expect_property_bundle_ok
fi
if [[ "$property_tail" == *137* ]]; then
    expect_tail_refusal 137 'V137 ended condition or area source data exists' <<'SQL'
INSERT INTO public.customer (office_id, name, managing_membership_id, data_source,
    data_purpose, retention_until)
SELECT office_id, 'Synthetic condition probe', id, 'boundary', 'boundary', current_date + 30
FROM public.office_membership WHERE role = 'OWNER' AND status = 'APPROVED' ORDER BY id LIMIT 1;
INSERT INTO public.customer_demand_condition (customer_id, deal_type, ended_at, end_reason)
SELECT id, 'SALE', now(), 'OTHER' FROM public.customer WHERE name = 'Synthetic condition probe';
SQL
    expect_tail_refusal 137 'V137 ended condition or area source data exists' <<'SQL'
INSERT INTO public.property (office_id, category_id, name, address, occupancy_status,
    managing_membership_id, registration_stage, area_source_basis)
SELECT m.office_id, (SELECT min(id) FROM public.property_category), 'Synthetic area probe',
       'Synthetic', 'VACANT', m.id, 'ACTIVE', 'Synthetic basis'
FROM public.office_membership m WHERE m.role = 'OWNER' AND m.status = 'APPROVED'
ORDER BY m.id LIMIT 1;
SQL
fi
if [[ "$property_tail" == *135* ]]; then
    expect_tail_refusal 135 'V135 building name data exists' <<'SQL'
INSERT INTO public.property (office_id, category_id, name, address, occupancy_status,
    managing_membership_id, registration_stage, building_name)
SELECT m.office_id, (SELECT min(id) FROM public.property_category), 'Synthetic building probe',
       'Synthetic', 'VACANT', m.id, 'ACTIVE', 'Synthetic building'
FROM public.office_membership m WHERE m.role = 'OWNER' AND m.status = 'APPROVED'
ORDER BY m.id LIMIT 1;
SQL
fi
for version in $(tr ' ' '\n' <<<"$property_tail" | sort -rn); do
    migrator < "$workdir/rollback-v$version.sql"
    expect_sql f migrator < "$workdir/verify-v$version.sql"
done
if [[ -n "$property_tail" ]]; then
    expect_sql t migrator -c "$property_columns_absent"
    expect_sql t migrator < "$workdir/verify-v101.sql"
fi
if [[ "$v132_installed" == 1 ]]; then
    v132_sql="$workdir/../../src/main/resources/db/migration/V132__staff_import_permissions.sql"
    expect_tail_refusal 132 'V132 permission history exists' <<'SQL'
WITH synthetic_user AS (
    INSERT INTO public.app_user (name, kakao_provider_key)
    VALUES ('Synthetic permission probe', 'test:permission-probe') RETURNING id
), actor AS (
    SELECT id, office_id FROM public.office_membership
    WHERE role = 'OWNER' AND status = 'APPROVED' ORDER BY id LIMIT 1
), staff AS (
    INSERT INTO public.office_membership (user_id, office_id, role, status)
    SELECT synthetic_user.id, actor.office_id, 'AGENT', 'PENDING'
    FROM synthetic_user CROSS JOIN actor RETURNING id, office_id, version
)
INSERT INTO public.import_permission_event
    (office_id, membership_id, membership_version, allowed, actor_membership_id)
SELECT staff.office_id, staff.id, staff.version, false, actor.id FROM staff CROSS JOIN actor;
SQL
    migrator < "$workdir/rollback-v132.sql"
    v132_absent="SELECT to_regclass('public.import_permission_event') IS NULL
        AND to_regclass('public.import_permission_event_id_seq') IS NULL
        AND to_regclass('public.ix_import_permission_latest') IS NULL"
    expect_sql t migrator -c "$v132_absent"
fi
if [[ "$v131_installed" == 1 ]]; then
    v131_sql="$workdir/../../src/main/resources/db/migration/V131__defer_visit_customer_until_link.sql"
    expect_tail_refusal 131 'V131 unlinked visit data exists' <<'SQL'
INSERT INTO public.visit_coordination
    (office_id, customer_id, manager_membership_id, status, period_start_date, period_end_date)
SELECT office_id, NULL, id, 'TIME_COLLECTING', current_date, current_date + 1
FROM public.office_membership WHERE role = 'OWNER' AND status = 'APPROVED' ORDER BY id LIMIT 1;
SQL
    migrator < "$workdir/rollback-v131.sql"
    v131_absent="SELECT to_regprocedure('public.sairo_guard_visit_customer_attachment()') IS NULL
        AND to_regprocedure('public.sairo_require_visit_link_customer()') IS NULL
        AND NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid = 'public.visit_coordination'::regclass
            AND conname = 'ck_visit_coordination_deferred_customer')
        AND EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'public.visit_coordination'::regclass
            AND attname = 'customer_id' AND attnotnull AND NOT attisdropped)"
    expect_sql t migrator -c "$v131_absent"
fi

# Undo the dependent V130 objects before exercising older schema rollbacks.
if [[ "$v130_installed" == 1 ]]; then
    v130_sql="$workdir/../../src/main/resources/db/migration/V130__add_internal_test_office_admission.sql"
    # Exercise each refusal independently. Never commit the synthetic row,
    # even if the guard accidentally allows the rollback to continue.
    expect_v130_refusal() {
        local result
        if result=$({
            echo 'BEGIN;'
            echo "$1"
            sed -e '/^BEGIN;$/d' -e 's/^COMMIT;$/ROLLBACK;/' "$workdir/rollback-v130.sql"
        } | migrator 2>&1); then
            echo "V130 reversal unexpectedly accepted admission data" >&2
            exit 1
        fi
        [[ "$result" == *"V130 admission data exists"* ]]
        expect_sql t migrator < "$workdir/verify-v130.sql"
    }
    expect_v130_refusal "INSERT INTO public.office (name, entity_type, internal_test_id)
        VALUES ('synthetic reversal probe', 'INDIVIDUAL', gen_random_uuid());"
    expect_v130_refusal "INSERT INTO public.internal_test_office_application
        (applicant_user_id, office_name, invited_by_operator_id, invited_at, expires_at)
        SELECT min(id), 'synthetic reversal probe', (SELECT min(id) FROM public.operator_account),
               now(), now() + interval '1 hour' FROM public.app_user;"
    migrator < "$workdir/rollback-v130.sql"
    expect_sql f migrator < "$workdir/verify-v130.sql"
    v130_absent="SELECT to_regclass('public.internal_test_office_application') IS NULL
        AND to_regprocedure('public.sairo_guard_internal_test_office_membership()') IS NULL
        AND NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'public.office'::regclass
            AND attname = 'internal_test_id' AND NOT attisdropped)
        AND (SELECT count(*) FROM pg_attribute WHERE attrelid = 'public.office'::regclass
            AND attnotnull AND NOT attisdropped AND attname IN ('registration_authority',
                'real_estate_license_number','business_registration_number',
                'representative_name','representative_phone','address')) = 6"
    expect_sql t migrator -c "$v130_absent"
fi
if [[ "$v123_installed" == 1 ]]; then
    v123_sql="$workdir/../../src/main/resources/db/migration/V123__record_member_legal_identity.sql"
    migrator < "$workdir/rollback-v123.sql"
    [[ $(migrator < "$workdir/verify-v123.sql") == f ]]
    [[ $(migrator -c "SELECT count(*) FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'office_membership'
          AND column_name IN ('legal_identity', 'legal_identity_confirmed_by_membership_id',
                              'legal_identity_confirmed_at')") == 0 ]]
    if { echo 'BEGIN;'; cat "$v123_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V123 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT count(*) FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'office_membership'
          AND column_name = 'legal_identity'") == 0 ]]
    { echo 'BEGIN;'; cat "$v123_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v123.sql"
    [[ $(migrator < "$workdir/verify-v123.sql") == t ]]
    echo "ROLLBACK_PASS V123 되돌리기 SQL이 법적 신분 열을 지운 뒤 다시 적용됩니다"
fi
if [[ "$v124_installed" == 1 ]]; then
    v124_sql="$workdir/../../src/main/resources/db/migration/V124__add_guest_link_consent_terms.sql"
    migrator < "$workdir/rollback-v124.sql"
    [[ $(migrator < "$workdir/verify-v124.sql") == f ]]
    [[ $(migrator -c "SELECT count(*) FROM public.terms_catalog
        WHERE terms_code IN ('GUEST_LINK_CONSENT_CUSTOMER', 'GUEST_LINK_CONSENT_APPROVER')
           OR (terms_code IN ('GUEST_LINK_NOTICE_CUSTOMER', 'GUEST_LINK_NOTICE_APPROVER')
               AND terms_version = '1.1')") == 0 ]]
    if { echo 'BEGIN;'; cat "$v124_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V124 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT count(*) FROM public.terms_catalog
        WHERE terms_code IN ('GUEST_LINK_CONSENT_CUSTOMER', 'GUEST_LINK_CONSENT_APPROVER')
           OR (terms_code IN ('GUEST_LINK_NOTICE_CUSTOMER', 'GUEST_LINK_NOTICE_APPROVER')
               AND terms_version = '1.1')") == 0 ]]
    { echo 'BEGIN;'; cat "$v124_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v124.sql"
    [[ $(migrator < "$workdir/verify-v124.sql") == t ]]
    echo "ROLLBACK_PASS V124 되돌리기 SQL이 동의 문구 항목을 지운 뒤 다시 적용됩니다"
fi
if [[ "$v125_installed" == 1 ]]; then
    v125_sql="$workdir/../../src/main/resources/db/migration/V125__add_billing_live_office_opening_event.sql"
    migrator < "$workdir/rollback-v125.sql"
    [[ $(migrator < "$workdir/verify-v125.sql") == f ]]
    [[ $(migrator -c "SELECT to_regclass('public.billing_live_office_opening_event') IS NULL
        AND to_regprocedure('public.billing_live_office_open(bigint)') IS NULL
        AND to_regprocedure('public.billing_guard_live_office_opening_event()') IS NULL") == t ]]
    if { echo 'BEGIN;'; cat "$v125_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V125 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT to_regclass('public.billing_live_office_opening_event') IS NULL") == t ]]
    { echo 'BEGIN;'; cat "$v125_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v125.sql"
    [[ $(migrator < "$workdir/verify-v125.sql") == t ]]
    echo "ROLLBACK_PASS V125 되돌리기 SQL이 개방 이력 표를 지운 뒤 다시 적용됩니다"
fi
if [[ "$v127_installed" == 1 ]]; then
    v127_sql="$workdir/../../src/main/resources/db/migration/V127__add_work_assignment_and_share.sql"
    migrator < "$workdir/rollback-v127.sql"
    [[ $(migrator < "$workdir/verify-v127.sql") == f ]]
    [[ $(migrator -c "SELECT to_regclass('public.work_assignment_event') IS NULL AND to_regclass('public.work_share') IS NULL") == t ]]
    if { echo 'BEGIN;'; cat "$v127_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V127 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT to_regclass('public.work_assignment_event') IS NULL AND to_regclass('public.work_share') IS NULL") == t ]]
    { echo 'BEGIN;'; cat "$v127_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v127.sql"
    [[ $(migrator < "$workdir/verify-v127.sql") == t ]]
    echo "ROLLBACK_PASS V127 되돌리기 SQL이 배정 이력·공동 담당 표를 지운 뒤 다시 적용됩니다"
fi
if [[ "$v128_installed" == 1 ]]; then
    v128_sql="$workdir/../../src/main/resources/db/migration/V128__create_mobile_device.sql"
    migrator < "$workdir/rollback-v128.sql"
    [[ $(migrator < "$workdir/verify-v128.sql") == f ]]
    [[ $(migrator -c "SELECT to_regclass('public.mobile_device') IS NULL") == t ]]
    if { echo 'BEGIN;'; cat "$v128_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V128 오류가 포함된 마이그레이션이 성공했습니다" >&2
        exit 1
    fi
    [[ $(migrator -c "SELECT to_regclass('public.mobile_device') IS NULL") == t ]]
    { echo 'BEGIN;'; cat "$v128_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v128.sql"
    [[ $(migrator < "$workdir/verify-v128.sql") == t ]]
    echo "ROLLBACK_PASS V128 되돌리기 SQL이 기기 표를 지운 뒤 다시 적용됩니다"
fi

if [[ "$v130_installed" == 1 ]]; then
    if { echo 'BEGIN;'; cat "$v130_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V130 unexpected success with injected migration error" >&2
        exit 1
    fi
    expect_sql t migrator -c "$v130_absent"
    { echo 'BEGIN;'; cat "$v130_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v130.sql"
    expect_sql t migrator < "$workdir/verify-v130.sql"
    echo "ROLLBACK_PASS V130 isolated empty schema reversal and reapplication"
fi

reapply_tail() {
    local version=$1 source=$2 absence_check=$3
    if { echo 'BEGIN;'; cat "$source"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V$version unexpected success with injected migration error" >&2
        exit 1
    fi
    expect_sql t migrator -c "$absence_check"
    { echo 'BEGIN;'; cat "$source"; echo 'COMMIT;'; } | migrator
    if [[ "$version" == 132 ]]; then
        migrator < "$workdir/apply-v132.sql"
    fi
    expect_sql t migrator < "$workdir/verify-v$version.sql"
    echo "ROLLBACK_PASS V$version guarded isolated reversal and reapplication"
}
if [[ "$v131_installed" == 1 ]]; then
    reapply_tail 131 "$v131_sql" "$v131_absent"
fi
if [[ "$v132_installed" == 1 ]]; then
    reapply_tail 132 "$v132_sql" "$v132_absent"
fi
for version in $property_tail; do
    property_sql=$(property_source "$version")
    if { echo 'BEGIN;'; cat "$property_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V$version unexpected success with injected migration error" >&2
        exit 1
    fi
    expect_sql f migrator < "$workdir/verify-v$version.sql"
    {
        echo 'BEGIN;'
        echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
        cat "$property_sql"
        echo 'COMMIT;'
    } | migrator
    if [[ "$version" != 135 ]]; then
        expect_sql f migrator < "$workdir/verify-v$version.sql"
        migrator < "$workdir/build-v$version.sql"
        migrator < "$workdir/build-v$version.sql"
    fi
    expect_sql t migrator < "$workdir/verify-v$version.sql"
    echo "ROLLBACK_PASS V$version isolated reversal, deferred reapplication and online build"
done
if [[ "$property_tail" == *138 ]]; then
    expect_property_bundle_ok
fi
for version in $import_tail; do
    import_sql=$(property_source "$version")
    if { echo 'BEGIN;'; cat "$import_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V$version unexpected success with injected migration error" >&2
        exit 1
    fi
    expect_sql f migrator < "$workdir/verify-v$version.sql"
    {
        echo 'BEGIN;'
        echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
        cat "$import_sql"
        echo 'COMMIT;'
    } | migrator
    case "$version" in
        140) ;;
        143|145)
            expect_sql f migrator < "$workdir/verify-v$version.sql"
            migrator < "$workdir/build-v$version.sql"
            migrator < "$workdir/build-v$version.sql"
            ;;
        *)
            expect_sql f migrator < "$workdir/verify-v$version.sql"
            migrator < "$workdir/apply-v$version.sql"
            ;;
    esac
    expect_verified_before_later "$version"
    echo "ROLLBACK_PASS V$version guarded isolated reversal and deferred reapplication"
done
if [[ "$import_tail" == *145 ]]; then
    expect_import_bundle
fi
for version in $added_versions; do
    if ! added_rollback "$version"; then
        expect_sql t migrator < "$workdir/verify-v$version.sql"
        echo "ROLLBACK_SKIP V$version states that it has no reversal"
        continue
    fi
    added_sql="$workdir/../../src/main/resources/db/migration/${added_migration[$version]}"
    if { echo 'BEGIN;'; cat "$added_sql"; echo 'SELECT 1 / 0;'; echo 'COMMIT;'; } | migrator; then
        echo "V$version unexpected success with injected migration error" >&2
        exit 1
    fi
    expect_sql f migrator < "$workdir/verify-v$version.sql"
    {
        echo 'BEGIN;'
        echo "SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on';"
        cat "$added_sql"
        echo 'COMMIT;'
    } | migrator
    for step in ${added_steps[$version]}; do
        [[ "$step" != none ]] || continue
        run_step "$step-v$version.sql"
        if ! same_when_repeated run_step "$step-v$version.sql"; then
            echo "The $step step of V$version does not give the same result when repeated after the reversal" >&2
            exit 1
        fi
    done
    run_added_steps "$version"
    expect_verified_before_later "$version"
    echo "ROLLBACK_PASS V$version isolated reversal and reapplication"
done
if [[ -n "$added_versions" && "$import_tail" == *145 ]]; then
    expect_sql t migrator < "$workdir/verify-v145.sql"
    expect_import_bundle
    echo "ROLLBACK_PASS V145 matches again after every later version returned"
fi

restore_sql() {
    "${compose[@]}" exec -T -e PGPASSWORD=isolated-admin db psql \
        -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -d boundary_restore -U boundary_admin "$@"
}
sql boundary_admin isolated-admin -c 'CREATE DATABASE boundary_restore TEMPLATE template0'
"${compose[@]}" exec -T -e PGPASSWORD=isolated-admin db pg_dump \
    -h 127.0.0.1 -U boundary_admin -d boundary_test --format=custom |
    "${compose[@]}" exec -T -e PGPASSWORD=isolated-admin db pg_restore --exit-on-error \
        -h 127.0.0.1 -U boundary_admin -d boundary_restore
restore_sql < "$workdir/revoke-public.sql"
restore_inventory="
SELECT (SELECT string_agg(version, ',' ORDER BY installed_rank) FROM public.flyway_schema_history WHERE success),
       (SELECT count(*) FROM public.billing_launch_trial_entitlement),
       (SELECT count(*) FROM public.subscription WHERE status = 'TRIAL'),
       (SELECT count(*) FROM public.billing_invoice),
       (SELECT count(*) FROM public.billing_charge_attempt),
       (SELECT status FROM public.platform_announcement WHERE title = 'boundary scheduler announcement')"
[[ $(restore_sql -c "$restore_inventory") == "$(migrator -c "$restore_inventory")" ]]
[[ $(restore_sql < "$workdir/verify-split.sql") == t ]]
core_grants="$workdir/../scripts/tests/core_grants.sql"
[[ -z $(restore_sql < "$core_grants") ]]
restore_sql -c 'REVOKE UPDATE ON public.office FROM sairo_member_runtime'
[[ $(restore_sql < "$core_grants") == 'sairo_member_runtime|office|UPDATE' ]]
restore_sql -c 'GRANT UPDATE ON public.office TO sairo_member_runtime'
if [[ "$v107_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v107.sql") == t ]]
fi
if [[ "$v109_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v109.sql") == t ]]
fi
if [[ "$v110_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v110.sql") == t ]]
fi
if [[ "$v111_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v111.sql") == t ]]
fi
if [[ "$v112_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v112.sql") == t ]]
fi
if [[ "$v113_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v113.sql") == t ]]
fi
if [[ "$v114_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v114.sql") == t ]]
fi
if [[ "$v115_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v115.sql") == t ]]
fi
if [[ "$v116_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v116.sql") == t ]]
fi
if [[ "$v117_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v117.sql") == t ]]
fi
if [[ "$v118_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v118.sql") == t ]]
fi
if [[ "$v119_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v119.sql") == t ]]
fi
if [[ "$v121_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v121.sql") == t ]]
fi
if [[ "$v122_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v122.sql") == t ]]
fi
if [[ "$v123_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v123.sql") == t ]]
fi
if [[ "$v124_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v124.sql") == t ]]
fi
if [[ "$v125_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v125.sql") == t ]]
fi
if [[ "$v127_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v127.sql") == t ]]
fi
if [[ "$v128_installed" == 1 ]]; then
    [[ $(restore_sql < "$workdir/verify-v128.sql") == t ]]
fi
if [[ "$v130_installed" == 1 ]]; then
    expect_sql t restore_sql < "$workdir/verify-v130.sql"
fi
if [[ "$v131_installed" == 1 ]]; then
    expect_sql t restore_sql < "$workdir/verify-v131.sql"
fi
if [[ "$v132_installed" == 1 ]]; then
    expect_sql t restore_sql < "$workdir/verify-v132.sql"
fi
for version in $property_tail $import_tail $edit_version $period_version $count_version $service_version $added_versions; do
    expect_sql t restore_sql < "$workdir/verify-v$version.sql"
done
echo "RESTORE_PASS isolated backup restores migration history, billing state and separated runtime privileges"
