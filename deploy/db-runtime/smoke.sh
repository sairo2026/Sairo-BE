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

role_relation_migration=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '101'")
v119_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '119'")
v121_installed=$(migrator -c "
    SELECT count(*) FROM public.flyway_schema_history WHERE success AND version = '121'")
smoke_expect_contains() {
    local label=$1 actual=$2 fragment=$3
    if [[ "$actual" != *"$fragment"* ]]; then
        echo "SMOKE_FAIL ${label} (포함해야 할 문구: ${fragment}, 실제: ${actual:-비어 있음})" >&2
        exit 1
    fi
}
smoke_expect() {
    local label=$1 actual=$2 expected=$3
    if [[ "$actual" != "$expected" ]]; then
        echo "SMOKE_FAIL ${label} (기대: ${expected}, 실제: ${actual:-비어 있음})" >&2
        exit 1
    fi
}
if [[ "$v121_installed" == 1 ]]; then
    smoke_expect "V121 verify가 처음 적용 상태에서 통과해야 함" "$(migrator < "$workdir/verify-v121.sql")" t
    migrator -c 'GRANT UPDATE ON public.office_registration_onsite_check TO sairo_operator_runtime'
    smoke_expect "운영 역할에 검사 표 UPDATE를 주면 V121 verify가 실패해야 함" "$(migrator < "$workdir/verify-v121.sql")" f
    migrator -c 'REVOKE UPDATE ON public.office_registration_onsite_check FROM sairo_operator_runtime'
    migrator -c 'GRANT DELETE ON public.office_registration_onsite_approval TO sairo_operator_runtime'
    smoke_expect "운영 역할에 승인 표 DELETE를 주면 V121 verify가 실패해야 함" "$(migrator < "$workdir/verify-v121.sql")" f
    migrator -c 'REVOKE DELETE ON public.office_registration_onsite_approval FROM sairo_operator_runtime'
    migrator -c 'GRANT SELECT ON public.office_onsite_designation TO sairo_member_runtime'
    smoke_expect "회원 역할에 지정 표 SELECT를 주면 V121 verify가 실패해야 함" "$(migrator < "$workdir/verify-v121.sql")" f
    migrator -c 'REVOKE SELECT ON public.office_onsite_designation FROM sairo_member_runtime'
    migrator -c 'REVOKE USAGE ON SEQUENCE public.office_registration_onsite_check_id_seq FROM sairo_operator_runtime'
    smoke_expect "운영 역할에서 검사 표 시퀀스 USAGE를 빼면 V121 verify가 실패해야 함" "$(migrator < "$workdir/verify-v121.sql")" f
    migrator -c 'GRANT USAGE ON SEQUENCE public.office_registration_onsite_check_id_seq TO sairo_operator_runtime'
    smoke_expect "시퀀스 권한을 되돌린 뒤 V121 verify가 통과해야 함" "$(migrator < "$workdir/verify-v121.sql")" t
    v121_mutations=(
        'ALTER TABLE public.office_registration_onsite_approval DROP CONSTRAINT fk_office_onsite_approval_recorder;'
        'ALTER TABLE public.office_registration_onsite_approval DROP CONSTRAINT fk_office_onsite_approval_registration;'
        'ALTER TABLE public.office_registration_onsite_approval DROP CONSTRAINT fk_office_onsite_approval_designation;'
        'ALTER TABLE public.office_registration_onsite_approval DROP CONSTRAINT ck_office_onsite_approval_maker_checker;'
        'ALTER TABLE public.office_onsite_designation DROP CONSTRAINT office_onsite_designation_registration_id_fkey;'
        'ALTER TABLE public.office_onsite_designation DROP CONSTRAINT ck_office_onsite_designation_consumed_registration;'
        'ALTER TABLE public.office_onsite_designation DROP CONSTRAINT ck_office_onsite_designation_maker_checker;'
        'DROP INDEX public.uq_office_onsite_designation_open;'
        'ALTER TABLE public.office_onsite_designation DISABLE TRIGGER office_onsite_designation_guard;'
        'ALTER TABLE public.office_registration_onsite_approval DISABLE TRIGGER office_registration_onsite_approval_validate;'
        'ALTER TABLE public.office_registration_onsite_approval DISABLE TRIGGER office_registration_onsite_approval_append_only;'
        'DROP TRIGGER office_registration_onsite_check_append_only ON public.office_registration_onsite_check;'
        'GRANT UPDATE (reason_note) ON public.office_onsite_designation TO sairo_operator_runtime;'
        'REVOKE UPDATE (status) ON public.office_onsite_designation FROM sairo_operator_runtime;'
        'REVOKE UPDATE (consumed_at) ON public.office_onsite_designation FROM sairo_operator_runtime;'
        'REVOKE INSERT ON public.office_registration_onsite_approval FROM sairo_operator_runtime;'
        'REVOKE SELECT ON public.office_registration_onsite_check FROM sairo_operator_runtime;'
        'REVOKE USAGE ON SEQUENCE public.office_onsite_designation_id_seq FROM sairo_operator_runtime;'
        'ALTER TABLE public.office_registration_onsite_check DISABLE TRIGGER office_registration_onsite_check_validate;'
        'DROP TRIGGER office_registration_onsite_approval_consumed ON public.office_registration_onsite_approval;'
        'ALTER TABLE public.office_registration_onsite_check ALTER COLUMN outcome DROP NOT NULL;'
        'ALTER TABLE public.office_registration_onsite_approval ALTER COLUMN approved_at DROP NOT NULL;'
        'ALTER TABLE public.office_registration_onsite_check ALTER COLUMN facts_digest TYPE VARCHAR(64);'
        'GRANT SELECT ON SEQUENCE public.office_registration_onsite_approval_id_seq TO sairo_operator_runtime;'
        'GRANT REFERENCES (id) ON public.office_registration_onsite_check TO sairo_operator_runtime;'
        'GRANT SELECT ON public.office_registration_onsite_check TO sairo_member_runtime;'
        'CREATE OR REPLACE FUNCTION public.reject_office_onsite_record_mutation() RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog, public AS $f$ BEGIN RETURN NEW; END; $f$;'
        'ALTER TABLE public.office_registration_onsite_approval DROP CONSTRAINT office_registration_onsite_approval_check_id_key;'
    )
    for mutation in "${v121_mutations[@]}"; do
        smoke_expect "V121 변이 후 verify가 실패해야 함: ${mutation}" "$({ echo 'BEGIN;'; echo "$mutation"; cat "$workdir/verify-v121.sql"; echo 'ROLLBACK;'; } | migrator)" f
    done
    smoke_expect "변이를 모두 되돌린 뒤 V121 verify가 통과해야 함" "$(migrator < "$workdir/verify-v121.sql")" t
    echo "VERIFY_PASS V121 검증이 핵심 외래키·검사·트리거·색인·열 권한 중 하나만 빠져도 실패합니다"
fi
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
    migrator < "$workdir/rollback-v101.sql"
    [[ $(migrator -c "
        SELECT count(*) FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'customer'
          AND column_name = 'has_role_relation'") == 0 ]]
    { echo 'BEGIN;'; cat "$workdir/../../src/main/resources/db/migration/V101__track_customer_role_relation.sql"; echo 'COMMIT;'; } | migrator
    [[ $(migrator < "$workdir/verify-v101.sql") == t ]]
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
    v121_sql="$workdir/../../src/main/resources/db/migration/V121__record_onsite_office_approval.sql"
    migrator < "$workdir/rollback-v121.sql"
    smoke_expect "되돌리기 직후 V121 verify가 실패해야 함" "$(migrator < "$workdir/verify-v121.sql")" f
    smoke_expect "되돌리기 뒤 V121 표 3개가 모두 없어야 함" "$(migrator -c "SELECT count(*) = 0 FROM pg_catalog.pg_class
        WHERE relname IN ('office_onsite_designation', 'office_registration_onsite_check',
                          'office_registration_onsite_approval')")" t
    { echo 'BEGIN;'; cat "$v121_sql"; echo 'COMMIT;'; } | migrator
    migrator < "$workdir/apply-v121.sql"
    smoke_expect "되돌리기 뒤 V121 표 재적용 후 verify가 통과해야 함" "$(migrator < "$workdir/verify-v121.sql")" t
    echo "ROLLBACK_PASS V121 되돌리기 SQL이 현장 확인 승인 표 3개를 지우고 다시 적용됩니다"
    migrator <<'SQL'
INSERT INTO public.operator_account (kakao_provider_key, name, status, totp_secret_encrypted)
VALUES ('v121-a', 'V121 기록자', 'ACTIVE', 'x'), ('v121-b', 'V121 승인자', 'ACTIVE', 'x');
INSERT INTO public.app_user (name, kakao_provider_key) VALUES ('V121 신청자', 'test:v121');
INSERT INTO public.office_registration (applicant_user_id, entity_type, registration_authority,
    real_estate_license_number, business_registration_number, requested_office_name,
    requested_representative_name, requested_representative_phone, requested_address,
    applicant_registration_relation, status)
SELECT id, 'INDIVIDUAL', '서울특별시 종로구', 'V121-L1', '1210000001', '사무소', '대표',
       '02-123-4567', '주소', 'REPRESENTATIVE', 'DRAFT'
FROM public.app_user WHERE kakao_provider_key = 'test:v121';
SQL
    migrator -c "BEGIN;
        INSERT INTO public.office_onsite_designation (registration_id, registration_authority,
            real_estate_license_number, business_registration_number, basis, reason_note, status,
            proposed_by_operator_id, proposed_at)
        SELECT r.id, r.registration_authority, r.real_estate_license_number,
               r.business_registration_number, 'DIRECT_VISIT', 'direct visit', 'PROPOSED',
               (SELECT id FROM public.operator_account WHERE kakao_provider_key = 'v121-a'), now()
        FROM public.office_registration r WHERE r.real_estate_license_number = 'V121-L1';
        DO \$\$
        DECLARE waiting BOOLEAN := false;
        BEGIN
            FOR i IN 1..300 LOOP
                PERFORM pg_catalog.pg_stat_clear_snapshot();
                waiting := EXISTS (SELECT FROM pg_catalog.pg_stat_activity
                    WHERE pid <> pg_backend_pid() AND wait_event_type = 'Lock'
                      AND query LIKE '%LOCK TABLE public.office_onsite_designation%');
                EXIT WHEN waiting;
                PERFORM pg_sleep(0.1);
            END LOOP;
            IF NOT waiting THEN
                RAISE EXCEPTION 'V121 rollback never waited for the table lock';
            END IF;
        END
        \$\$;
        COMMIT;" >/dev/null &
    v121_writer=$!
    v121_writer_locked=f
    for _ in $(seq 1 100); do
        v121_writer_locked=$(migrator -c "SELECT count(*) >= 1 FROM pg_catalog.pg_locks
            WHERE relation = 'public.office_onsite_designation'::regclass
              AND mode = 'RowExclusiveLock' AND granted")
        [[ $v121_writer_locked == t ]] && break
        sleep 0.1
    done
    smoke_expect "V121 작성자의 지정 표 행 잠금이 관측되어야 함" "$v121_writer_locked" t
    if v121_rollback_error=$(migrator < "$workdir/rollback-v121.sql" 2>&1 >/dev/null); then
        echo "V121 되돌리기가 먼저 커밋된 쓰기 트랜잭션의 지정 행을 지웠습니다" >&2
        exit 1
    fi
    smoke_expect_contains "V121 되돌리기는 기록 존재를 이유로 거부해야 함" "${v121_rollback_error}" "V121 records exist"
    if ! wait "$v121_writer"; then
        echo "SMOKE_FAIL V121 작성자가 되돌리기의 표 잠금 대기를 관측하지 못했거나 실패했습니다" >&2
        exit 1
    fi
    smoke_expect "겹친 쓰기 되돌리기 거부 뒤 지정 행 1건이 보존되어야 함" "$(migrator -c "SELECT count(*) FROM public.office_onsite_designation")" 1
    smoke_expect "겹친 쓰기 되돌리기 거부 뒤 V121 verify가 통과해야 함" "$(migrator < "$workdir/verify-v121.sql")" t
    sql sairo_operator_runtime isolated-operator <<'SQL'
UPDATE public.office_onsite_designation SET status = 'APPROVED',
    approved_by_operator_id = (SELECT id FROM public.operator_account WHERE kakao_provider_key = 'v121-b'),
    approved_at = now(), expires_at = now() + interval '30 days'
WHERE real_estate_license_number = 'V121-L1';
INSERT INTO public.office_registration_onsite_check (registration_id, designation_id,
    applicant_user_id, recorded_by_operator_id, recorded_at, basis, outcome, official_source_type,
    official_lookup_result, official_checked_at, business_status, license_number_verified,
    business_status_verified, representative_authority_verified, identity_verified,
    official_source_note, field_check_note, facts_digest)
SELECT d.registration_id, d.id, r.applicant_user_id, d.proposed_by_operator_id, now(),
       'ONSITE_VISIT', 'READY', 'OTHER_OFFICIAL', 'MATCHED', now(), 'OPERATING', true, true, true,
       true, '근거', '현장', repeat('a', 64)
FROM public.office_onsite_designation d
JOIN public.office_registration r ON r.id = d.registration_id
WHERE d.real_estate_license_number = 'V121-L1';
SQL
    migrator <<'SQL'
INSERT INTO public.office (name, entity_type, registration_authority, real_estate_license_number,
    business_registration_number, representative_name, representative_phone, address)
VALUES ('사무소', 'INDIVIDUAL', '서울특별시 종로구', 'V121-L1', '1210000001', '대표', '02-123-4567', '주소');
UPDATE public.office_registration SET status = 'APPROVED', reviewed_at = now(),
    resulting_office_id = (SELECT id FROM public.office WHERE real_estate_license_number = 'V121-L1')
WHERE real_estate_license_number = 'V121-L1';
SQL
    if sql sairo_operator_runtime isolated-operator <<'SQL' >/dev/null 2>&1
INSERT INTO public.office_registration_onsite_approval (registration_id, check_id, designation_id,
    office_id, recorded_by_operator_id, approved_by_operator_id, approved_at, basis, result,
    license_number_verified, business_status_verified, representative_authority_verified,
    identity_verified, official_source_note)
SELECT c.registration_id, c.id, c.designation_id, r.resulting_office_id, c.recorded_by_operator_id,
       (SELECT id FROM public.operator_account WHERE kakao_provider_key = 'v121-b'), now(),
       'ONSITE_VISIT', 'APPROVED', true, true, true, true, '근거'
FROM public.office_registration_onsite_check c
JOIN public.office_registration r ON r.id = c.registration_id
WHERE r.real_estate_license_number = 'V121-L1';
SQL
    then
        echo "V121 승인 기록이 지정 소진 없이 커밋되었습니다" >&2
        exit 1
    fi
    sql sairo_operator_runtime isolated-operator <<'SQL'
BEGIN;
INSERT INTO public.office_registration_onsite_approval (registration_id, check_id, designation_id,
    office_id, recorded_by_operator_id, approved_by_operator_id, approved_at, basis, result,
    license_number_verified, business_status_verified, representative_authority_verified,
    identity_verified, official_source_note)
SELECT c.registration_id, c.id, c.designation_id, r.resulting_office_id, c.recorded_by_operator_id,
       (SELECT id FROM public.operator_account WHERE kakao_provider_key = 'v121-b'), now(),
       'ONSITE_VISIT', 'APPROVED', true, true, true, true, '근거'
FROM public.office_registration_onsite_check c
JOIN public.office_registration r ON r.id = c.registration_id
WHERE r.real_estate_license_number = 'V121-L1';
UPDATE public.office_onsite_designation SET status = 'CONSUMED',
    consumed_registration_id = registration_id, consumed_at = now()
WHERE real_estate_license_number = 'V121-L1';
COMMIT;
SQL
    smoke_expect "승인 행과 소진된 지정이 한 쌍 생겨야 함" "$(migrator -c "SELECT count(*) FROM public.office_registration_onsite_approval a
        JOIN public.office_onsite_designation d ON d.id = a.designation_id AND d.status = 'CONSUMED'")" 1
    if v121_rollback_error=$(migrator < "$workdir/rollback-v121.sql" 2>&1 >/dev/null); then
        echo "V121 되돌리기가 승인 기록이 있는 표를 지웠습니다" >&2
        exit 1
    fi
    smoke_expect_contains "V121 되돌리기는 기록 존재를 이유로 거부해야 함" "${v121_rollback_error}" "V121 records exist"
    smoke_expect "기록이 있는 상태의 되돌리기 거부 뒤 verify가 통과해야 함" "$(migrator < "$workdir/verify-v121.sql")" t
    echo "ROLLBACK_PASS V121 되돌리기는 겹친 쓰기가 먼저 커밋되거나 기록이 있으면 거부하고 행을 보존하며 운영 계정의 승인 INSERT가 트리거 검증을 통과합니다"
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
smoke_expect "복원본 이력·청구·공지 인벤토리가 원본과 같아야 함" "$(restore_sql -c "$restore_inventory")" "$(migrator -c "$restore_inventory")"
smoke_expect "복원본 verify-split가 통과해야 함" "$(restore_sql < "$workdir/verify-split.sql")" t
if [[ "$v107_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v107가 통과해야 함" "$(restore_sql < "$workdir/verify-v107.sql")" t
fi
if [[ "$v109_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v109가 통과해야 함" "$(restore_sql < "$workdir/verify-v109.sql")" t
fi
if [[ "$v110_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v110가 통과해야 함" "$(restore_sql < "$workdir/verify-v110.sql")" t
fi
if [[ "$v111_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v111가 통과해야 함" "$(restore_sql < "$workdir/verify-v111.sql")" t
fi
if [[ "$v112_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v112가 통과해야 함" "$(restore_sql < "$workdir/verify-v112.sql")" t
fi
if [[ "$v113_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v113가 통과해야 함" "$(restore_sql < "$workdir/verify-v113.sql")" t
fi
if [[ "$v114_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v114가 통과해야 함" "$(restore_sql < "$workdir/verify-v114.sql")" t
fi
if [[ "$v115_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v115가 통과해야 함" "$(restore_sql < "$workdir/verify-v115.sql")" t
fi
if [[ "$v116_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v116가 통과해야 함" "$(restore_sql < "$workdir/verify-v116.sql")" t
fi
if [[ "$v117_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v117가 통과해야 함" "$(restore_sql < "$workdir/verify-v117.sql")" t
fi
if [[ "$v118_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v118가 통과해야 함" "$(restore_sql < "$workdir/verify-v118.sql")" t
fi
if [[ "$v119_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v119가 통과해야 함" "$(restore_sql < "$workdir/verify-v119.sql")" t
fi
if [[ "$v121_installed" == 1 ]]; then
    smoke_expect "복원본 verify-v121가 통과해야 함" "$(restore_sql < "$workdir/verify-v121.sql")" t
fi
echo "RESTORE_PASS isolated backup restores migration history, billing state and separated runtime privileges"
