-- 대표 단독 운영 권한
-- REPRESENTATIVE 역할을 가진 활성 운영자는 두 운영자 승인 절차를 혼자 마칠 수 있다.
-- 이 마이그레이션은 누구에게도 역할을 주지 않는다. 최초 지정과 복구는 마이그레이터만 실행할 수 있는
-- ops_assign_representative 함수로 한다. 일반 운영자 API는 이 역할을 주거나 바꾸거나 회수할 수 없다.

-- 1. 역할 값
DO $$
DECLARE
    constraint_row record;
    dropped integer := 0;
BEGIN
    FOR constraint_row IN
        SELECT conname FROM pg_constraint
         WHERE conrelid = 'public.operator_role_assignment'::regclass AND contype = 'c'
           AND position('EXEC_VIEW' IN pg_get_constraintdef(oid)) > 0
    LOOP
        EXECUTE format('ALTER TABLE public.operator_role_assignment DROP CONSTRAINT %I', constraint_row.conname);
        dropped := dropped + 1;
    END LOOP;
    IF dropped <> 1 THEN
        RAISE EXCEPTION 'expected one operator role check, found %', dropped;
    END IF;
END;
$$;

ALTER TABLE operator_role_assignment ADD CONSTRAINT ck_operator_role_assignment_role
    CHECK (role IN ('SECURITY_ADMIN', 'REVIEW', 'SUPPORT', 'BILLING', 'MIGRATION', 'PRIVACY', 'OPS',
                    'EXEC_VIEW', 'REPRESENTATIVE'));

COMMENT ON COLUMN operator_role_assignment.role IS
    '운영자 역할이다. REPRESENTATIVE는 대표 단독 운영 권한이며 마이그레이터 함수나 다른 대표만 주고 회수한다';

-- 2. 요청자와 승인자가 달라야 한다는 검사를 "다르거나, 그 시점에 대표인 운영자"로 바꾼다.
--    결합된 검사는 나머지 조건을 그대로 다시 만든다.
DO $$
DECLARE
    target record;
    constraint_row record;
    dropped integer;
BEGIN
    FOR target IN
        SELECT * FROM (VALUES
            ('ops_approval_request', 'approved_by_operator_id <> requested_by_operator_id'),
            ('ops_approval_request', 'approved_by_operator_id <> beneficiary_operator_id'),
            ('ops_approval_request', 'rejected_by_operator_id <> requested_by_operator_id'),
            ('trial_event', 'approved_by_operator_id <> created_by_operator_id'),
            ('price_schedule', 'approved_by_operator_id <> created_by_operator_id'),
            ('billing_start_customer_agreement', 'approved_by_operator_id <> created_by_operator_id'),
            ('promotion_campaign', 'activated_by_operator_id <> created_by_operator_id'),
            ('billing_launch_promotion_policy_revision', 'approved_by_operator_id <> proposed_by_operator_id'),
            ('billing_launch_promotion_target', 'approved_by_operator_id <> proposed_by_operator_id'),
            ('legal_authority_request', 'approved_by_operator_id <> recorded_by_operator_id'),
            ('deletion_queue', 'executed_by_operator_id <> verified_by_operator_id'),
            ('deletion_queue', 'hold_requested_by_operator_id <> hold_requested_approver_id')
        ) AS t(table_name, pattern)
    LOOP
        dropped := 0;
        FOR constraint_row IN
            SELECT conname FROM pg_constraint
             WHERE conrelid = format('public.%I', target.table_name)::regclass AND contype = 'c'
               AND position(target.pattern IN pg_get_constraintdef(oid)) > 0
        LOOP
            EXECUTE format('ALTER TABLE public.%I DROP CONSTRAINT %I', target.table_name, constraint_row.conname);
            dropped := dropped + 1;
        END LOOP;
        IF dropped <> 1 THEN
            RAISE EXCEPTION 'expected one check on % for %, found %', target.table_name, target.pattern, dropped;
        END IF;
    END LOOP;
END;
$$;

ALTER TABLE billing_launch_promotion_target ADD CONSTRAINT ck_launch_promotion_target_approved_after
    CHECK (approved_at IS NULL OR approved_at >= proposed_at);

ALTER TABLE legal_authority_request ADD CONSTRAINT ck_legal_authority_request_provided
    CHECK (decision NOT IN ('PROVIDED', 'PARTIALLY_PROVIDED')
        OR (provided_items IS NOT NULL AND provided_at IS NOT NULL AND approved_by_operator_id IS NOT NULL));

ALTER TABLE deletion_queue ADD CONSTRAINT ck_deletion_queue_success_verified
    CHECK (result IS DISTINCT FROM 'SUCCESS'
        OR (executed_by_operator_id IS NOT NULL AND verified_by_operator_id IS NOT NULL
            AND verified_at IS NOT NULL AND storage_result IN ('SUCCESS', 'EXCLUDED')
            AND search_index_result IN ('SUCCESS', 'EXCLUDED') AND file_result IN ('SUCCESS', 'EXCLUDED')
            AND temporary_export_result IN ('SUCCESS', 'EXCLUDED')));

ALTER TABLE deletion_queue ADD CONSTRAINT ck_deletion_hold_request CHECK (
    (hold_request_version IS NULL AND hold_requested_by_operator_id IS NULL AND hold_requested_approver_id IS NULL)
    OR (hold_request_version IS NOT NULL AND hold_request_version > 0 AND hold_requested_by_operator_id IS NOT NULL
        AND hold_requested_approver_id IS NOT NULL
        AND exclusion_reason IS NOT NULL AND hold_expires_at IS NOT NULL AND exclusion_reviewed_at IS NOT NULL)
);

-- 결정자(TG_ARGV[0])가 상대 당사자(TG_ARGV[1..]) 중 누구와 같으면, 그 행을 쓰는 시점에 활성 대표일 때만 통과한다.
-- 결정자와 당사자 값이 바뀌지 않은 갱신은 다시 보지 않으므로 과거에 대표로 결정한 행은 그대로 남는다.
CREATE FUNCTION ops_guard_distinct_decider() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    new_row jsonb := to_jsonb(NEW);
    old_row jsonb;
    decider text := new_row ->> TG_ARGV[0];
    changed boolean;
    i integer;
BEGIN
    IF decider IS NULL THEN
        RETURN NULL;
    END IF;
    IF TG_OP = 'UPDATE' THEN
        old_row := to_jsonb(OLD);
        changed := (old_row ->> TG_ARGV[0]) IS DISTINCT FROM decider;
        FOR i IN 1 .. TG_NARGS - 1 LOOP
            changed := changed OR (old_row ->> TG_ARGV[i]) IS DISTINCT FROM (new_row ->> TG_ARGV[i]);
        END LOOP;
        IF NOT changed THEN
            RETURN NULL;
        END IF;
    END IF;
    FOR i IN 1 .. TG_NARGS - 1 LOOP
        IF (new_row ->> TG_ARGV[i]) = decider AND NOT EXISTS (
            SELECT FROM operator_role_assignment r
              JOIN operator_account a ON a.id = r.operator_account_id
             WHERE a.id = decider::bigint AND a.status = 'ACTIVE' AND r.role = 'REPRESENTATIVE'
        ) THEN
            RAISE EXCEPTION USING ERRCODE = '23514',
                MESSAGE = format('%s.%s must differ from %s unless the active representative decides',
                                 TG_TABLE_NAME, TG_ARGV[0], TG_ARGV[i]);
        END IF;
    END LOOP;
    RETURN NULL;
END;
$$;

CREATE TRIGGER ops_guard_approval_request_approver
AFTER INSERT OR UPDATE ON ops_approval_request FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('approved_by_operator_id', 'requested_by_operator_id', 'beneficiary_operator_id');

CREATE TRIGGER ops_guard_approval_request_rejecter
AFTER INSERT OR UPDATE ON ops_approval_request FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('rejected_by_operator_id', 'requested_by_operator_id', 'beneficiary_operator_id');

CREATE TRIGGER ops_guard_trial_event_approver
AFTER INSERT OR UPDATE ON trial_event FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('approved_by_operator_id', 'created_by_operator_id');

CREATE TRIGGER ops_guard_price_schedule_approver
AFTER INSERT OR UPDATE ON price_schedule FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('approved_by_operator_id', 'created_by_operator_id');

CREATE TRIGGER ops_guard_start_customer_agreement_approver
AFTER INSERT OR UPDATE ON billing_start_customer_agreement FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('approved_by_operator_id', 'created_by_operator_id');

CREATE TRIGGER ops_guard_promotion_campaign_activator
AFTER INSERT OR UPDATE ON promotion_campaign FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('activated_by_operator_id', 'created_by_operator_id');

CREATE TRIGGER ops_guard_launch_promotion_target_approver
AFTER INSERT OR UPDATE ON billing_launch_promotion_target FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('approved_by_operator_id', 'proposed_by_operator_id');

CREATE TRIGGER ops_guard_legal_authority_request_approver
AFTER INSERT OR UPDATE ON legal_authority_request FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('approved_by_operator_id', 'recorded_by_operator_id');

CREATE TRIGGER ops_guard_deletion_queue_verifier
AFTER INSERT OR UPDATE ON deletion_queue FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('verified_by_operator_id', 'executed_by_operator_id');

CREATE TRIGGER ops_guard_deletion_queue_hold_approver
AFTER INSERT OR UPDATE ON deletion_queue FOR EACH ROW
EXECUTE FUNCTION ops_guard_distinct_decider('hold_requested_approver_id', 'hold_requested_by_operator_id');

-- 정책 개정 트리거는 승인 1회·내용 불변을 그대로 지키고, 제안자 본인 승인만 활성 대표에게 허용한다.
CREATE OR REPLACE FUNCTION billing_guard_launch_promotion_policy_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.proposed_by_operator_id IS NULL OR NEW.approved_at IS NOT NULL
           OR NEW.approved_by_operator_id IS NOT NULL THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'policy revision requires an operator proposal';
        END IF;
        NEW.proposed_at := clock_timestamp();
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.approved_at IS NOT NULL OR NEW.approved_by_operator_id IS NULL
           OR (NEW.approved_by_operator_id = OLD.proposed_by_operator_id AND NOT EXISTS (
                SELECT FROM operator_role_assignment r
                  JOIN operator_account a ON a.id = r.operator_account_id
                 WHERE a.id = NEW.approved_by_operator_id AND a.status = 'ACTIVE'
                   AND r.role = 'REPRESENTATIVE'))
           OR (to_jsonb(NEW) - ARRAY['approved_by_operator_id', 'approved_at'])
              <> (to_jsonb(OLD) - ARRAY['approved_by_operator_id', 'approved_at']) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'only independent policy approval is allowed';
        END IF;
        NEW.approved_at := clock_timestamp();
    ELSE
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'policy revisions are durable';
    END IF;
    RETURN NEW;
END;
$$;

-- 3. 마지막 활성 대표를 잃지 않게 한다. 역할 회수, 역할 행 변경, 계정 비활성화를 모두 막는다.
CREATE FUNCTION ops_guard_representative_continuity() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    leaving bigint;
BEGIN
    IF TG_TABLE_NAME = 'operator_role_assignment' THEN
        IF OLD.role <> 'REPRESENTATIVE'
           OR (TG_OP = 'UPDATE' AND NEW.role = 'REPRESENTATIVE'
               AND NEW.operator_account_id = OLD.operator_account_id) THEN
            RETURN NULL;
        END IF;
        leaving := OLD.operator_account_id;
        IF NOT EXISTS (SELECT FROM operator_account WHERE id = leaving AND status = 'ACTIVE') THEN
            RETURN NULL;
        END IF;
    ELSE
        IF OLD.status <> 'ACTIVE' OR NEW.status = 'ACTIVE' OR NOT EXISTS (
            SELECT FROM operator_role_assignment
             WHERE operator_account_id = OLD.id AND role = 'REPRESENTATIVE'
        ) THEN
            RETURN NULL;
        END IF;
        leaving := OLD.id;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('ops:representative', 0));
    IF NOT EXISTS (
        SELECT FROM operator_role_assignment r
          JOIN operator_account a ON a.id = r.operator_account_id
         WHERE r.role = 'REPRESENTATIVE' AND a.status = 'ACTIVE' AND a.id <> leaving
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'the last active representative must be kept';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER ops_guard_representative_role_continuity
AFTER UPDATE OR DELETE ON operator_role_assignment FOR EACH ROW
EXECUTE FUNCTION ops_guard_representative_continuity();

CREATE TRIGGER ops_guard_representative_account_continuity
AFTER UPDATE OF status ON operator_account FOR EACH ROW
EXECUTE FUNCTION ops_guard_representative_continuity();

-- 4. 최초 지정과 복구. 마이그레이터 계정만 실행한다(PUBLIC과 앱 실행 계정의 실행 권한 회수).
--    운영자 ID와 그 행의 카카오 식별값 SHA-256이 함께 맞아야 하며, 활성이고 2차 인증을 등록한 계정만 받는다.
CREATE FUNCTION ops_assign_representative(
    p_operator_id bigint, p_expected_provider_key_sha256 text, p_reason text)
RETURNS bigint LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    account record;
    assignment_id bigint;
BEGIN
    IF p_reason IS NULL OR length(btrim(p_reason)) < 5 THEN
        RAISE EXCEPTION 'a recorded reason of at least five characters is required';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('ops:representative', 0));
    SELECT id, kakao_provider_key, status, totp_secret_encrypted INTO account
      FROM public.operator_account WHERE id = p_operator_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'operator % does not exist', p_operator_id;
    END IF;
    IF account.status <> 'ACTIVE' OR account.totp_secret_encrypted = 'SYSTEM_ACCOUNT' THEN
        RAISE EXCEPTION 'operator % is not an active operator with enrolled MFA', p_operator_id;
    END IF;
    IF p_expected_provider_key_sha256 IS NULL
       OR encode(sha256(convert_to(account.kakao_provider_key, 'UTF8')), 'hex')
          <> lower(btrim(p_expected_provider_key_sha256)) THEN
        RAISE EXCEPTION 'identity marker does not match operator %', p_operator_id;
    END IF;
    IF EXISTS (SELECT FROM public.operator_role_assignment
                WHERE operator_account_id = p_operator_id AND role = 'REPRESENTATIVE') THEN
        RAISE EXCEPTION 'operator % already holds the representative role', p_operator_id;
    END IF;
    INSERT INTO public.operator_role_assignment (operator_account_id, role, assigned_at)
    VALUES (p_operator_id, 'REPRESENTATIVE', now())
    RETURNING id INTO assignment_id;
    INSERT INTO public.ops_audit_log (operator_account_id, action_type, target_type, target_id, detail)
    VALUES (p_operator_id, 'OPERATOR_REPRESENTATIVE_ASSIGNED_BY_MIGRATOR', 'OPERATOR', p_operator_id,
            format('db_role=%s reason=%s', session_user, btrim(p_reason)));
    RETURN assignment_id;
END;
$$;

REVOKE ALL ON FUNCTION ops_assign_representative(bigint, text, text) FROM PUBLIC;

DO $$
DECLARE
    runtime_role text;
BEGIN
    FOREACH runtime_role IN ARRAY ARRAY['sairo_app', 'sairo_member_runtime', 'sairo_operator_runtime'] LOOP
        IF EXISTS (SELECT FROM pg_roles WHERE rolname = runtime_role) AND runtime_role <> current_user THEN
            EXECUTE format('REVOKE ALL ON FUNCTION public.ops_assign_representative(bigint, text, text) FROM %I',
                           runtime_role);
        END IF;
    END LOOP;
END;
$$;

COMMENT ON FUNCTION ops_assign_representative(bigint, text, text) IS
    '대표 권한 최초 지정·복구용. 마이그레이터만 실행하며 운영자 ID와 카카오 식별값 SHA-256이 같아야 한다';
COMMENT ON FUNCTION ops_guard_distinct_decider() IS
    '요청자·제안자와 승인자가 같으면 그 시점의 활성 대표일 때만 허용한다';
COMMENT ON FUNCTION ops_guard_representative_continuity() IS
    '마지막 활성 대표의 역할 회수·계정 비활성화를 막는다';
