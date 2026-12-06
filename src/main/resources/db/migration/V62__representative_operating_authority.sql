-- 대표 단독 운영 권한
-- REPRESENTATIVE 역할을 가진 활성 운영자는 운영 승인 절차(가격·이벤트·정액 시작 합의·프로모션·출시 혜택 정책과 대상,
-- 출시 유료 프로모션 정책·특별 혜택 발급 제어 개정)를 혼자 마칠 수 있다. 원문 열람 승인, 법적 요청 자료 제공, 삭제 검증·삭제 보류 승인은 대표라도 두 운영자 규칙을 그대로 따른다.
-- 이 마이그레이션은 누구에게도 역할을 주지 않는다. 최초 지정과 복구는 마이그레이터만 실행하는 ops_assign_representative로,
-- 이후 지정·회수는 앱이 활성 대표 본인임을 확인한 뒤 ops_grant_representative·ops_revoke_representative로 한다.
-- 앱 실행 계정은 대표 역할 행을 직접 쓰거나 지울 수 없다.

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

-- 2. 대표 여부 확인. 트리거는 쓰는 계정의 권한으로 실행되므로, 운영자 테이블을 읽을 수 없는 회원 실행 계정도
--    같은 결과를 얻도록 소유자 권한으로 활성 대표 여부(참·거짓)만 돌려준다.
CREATE FUNCTION ops_is_active_representative(p_operator_id bigint)
RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT EXISTS (
        SELECT FROM public.operator_role_assignment r
          JOIN public.operator_account a ON a.id = r.operator_account_id
         WHERE a.id = p_operator_id AND a.status = 'ACTIVE' AND r.role = 'REPRESENTATIVE');
$$;

-- 3. 결정자와 상대 당사자가 달라야 한다는 검사를 "다르거나, 그 시점에 대표인 운영자"로 바꾼다.
--    결합된 검사는 나머지 조건을 그대로 다시 만든다.
DO $$
DECLARE
    target record;
    constraint_row record;
    dropped integer;
BEGIN
    FOR target IN
        SELECT * FROM (VALUES
            ('trial_event', 'approved_by_operator_id <> created_by_operator_id'),
            ('price_schedule', 'approved_by_operator_id <> created_by_operator_id'),
            ('billing_start_customer_agreement', 'approved_by_operator_id <> created_by_operator_id'),
            ('promotion_campaign', 'activated_by_operator_id <> created_by_operator_id'),
            ('billing_launch_promotion_policy_revision', 'approved_by_operator_id <> proposed_by_operator_id'),
            ('billing_launch_promotion_target', 'approved_by_operator_id <> proposed_by_operator_id')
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

-- 결정자(TG_ARGV[0])가 상대 당사자(TG_ARGV[1..]) 중 누구와 같으면, 그 행을 쓰는 시점에 활성 대표일 때만 통과한다.
-- 결정자와 당사자 값이 바뀌지 않은 갱신은 다시 보지 않으므로 과거에 대표로 결정한 행은 그대로 남는다.
CREATE FUNCTION ops_guard_distinct_decider() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp AS $$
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
        IF (new_row ->> TG_ARGV[i]) = decider
           AND NOT public.ops_is_active_representative(decider::bigint) THEN
            RAISE EXCEPTION USING ERRCODE = '23514',
                MESSAGE = format('%s.%s must differ from %s unless the active representative decides',
                                 TG_TABLE_NAME, TG_ARGV[0], TG_ARGV[i]);
        END IF;
    END LOOP;
    RETURN NULL;
END;
$$;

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
           OR (NEW.approved_by_operator_id = OLD.proposed_by_operator_id
               AND NOT public.ops_is_active_representative(NEW.approved_by_operator_id))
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

-- V61의 출시 유료 프로모션 정책·특별 혜택 발급 제어 개정 승인 규칙도 같은 예외를 둔다. 두 트리거는 이 함수를 그대로 부르므로
-- 함수 본문만 바꾼다(V61 파일과 권한·소유자는 그대로). 제안자와 다르면 대표 확인을 부르지 않는다.
CREATE OR REPLACE FUNCTION billing_promotion_approval_allowed(proposer bigint, approver bigint)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT CASE
        WHEN proposer IS NULL OR approver IS NULL THEN false
        WHEN proposer <> approver THEN true
        ELSE public.ops_is_active_representative(approver)
    END;
$$;

COMMENT ON FUNCTION billing_promotion_approval_allowed(bigint, bigint) IS '출시 유료 프로모션 정책과 특별 혜택 발급 제어 개정의 승인자 판정 규칙이다. 제안자와 다른 운영자가 승인하거나, 그 시점에 활성 대표인 제안자가 직접 결정한다. 승인 권한 모델이 바뀌면 이 함수와 같은 이름의 서비스 규칙만 바꾼다.';

-- 4.대표 역할 행은 테이블 소유자 권한으로만 쓴다. 마이그레이터와 아래 SECURITY DEFINER 함수는 통과하고,
--    분리 실행 계정이 직접 넣거나 바꾸거나 지우는 것은 막는다.
CREATE FUNCTION ops_guard_representative_row_writer() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF ((TG_OP <> 'DELETE' AND NEW.role = 'REPRESENTATIVE') OR (TG_OP <> 'INSERT' AND OLD.role = 'REPRESENTATIVE'))
       AND NOT pg_catalog.pg_has_role(current_user,
               (SELECT c.relowner FROM pg_catalog.pg_class c WHERE c.oid = TG_RELID), 'USAGE') THEN
        RAISE EXCEPTION USING ERRCODE = '42501',
            MESSAGE = 'representative role rows change only through the representative functions';
    END IF;
    IF TG_OP = 'DELETE' THEN
        RETURN OLD;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ops_guard_representative_row_writer
BEFORE INSERT OR UPDATE OR DELETE ON operator_role_assignment FOR EACH ROW
EXECUTE FUNCTION ops_guard_representative_row_writer();

-- 5. 마지막 활성 대표를 잃지 않게 한다. 역할 회수, 역할 행 변경, 계정 비활성화를 모두 막는다.
CREATE FUNCTION ops_guard_representative_continuity() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp AS $$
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
        IF NOT EXISTS (SELECT FROM public.operator_account WHERE id = leaving AND status = 'ACTIVE') THEN
            RETURN NULL;
        END IF;
    ELSE
        IF OLD.status <> 'ACTIVE' OR NEW.status = 'ACTIVE' OR NOT EXISTS (
            SELECT FROM public.operator_role_assignment
             WHERE operator_account_id = OLD.id AND role = 'REPRESENTATIVE'
        ) THEN
            RETURN NULL;
        END IF;
        leaving := OLD.id;
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('ops:representative', 0::bigint));
    IF NOT EXISTS (
        SELECT FROM public.operator_role_assignment r
          JOIN public.operator_account a ON a.id = r.operator_account_id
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

-- 6. 대표가 될 수 있는 계정: 활성, 2차 인증 사용·등록, 시스템 계정이 아님.
CREATE FUNCTION ops_representative_eligible(p_operator_id bigint)
RETURNS boolean LANGUAGE sql STABLE SET search_path = pg_catalog, pg_temp AS $$
    SELECT EXISTS (
        SELECT FROM public.operator_account
         WHERE id = p_operator_id AND status = 'ACTIVE' AND mfa_enabled
           AND totp_secret_encrypted IS NOT NULL
           AND totp_secret_encrypted IS DISTINCT FROM 'SYSTEM_ACCOUNT'
           AND kakao_provider_key NOT LIKE 'system:%');
$$;

-- 7. 최초 지정과 복구. 마이그레이터 계정만 실행한다(PUBLIC과 앱 실행 계정의 실행 권한 회수).
--    운영자 ID와 그 행의 카카오 식별값 SHA-256이 함께 맞아야 한다.
CREATE FUNCTION ops_assign_representative(
    p_operator_id bigint, p_expected_provider_key_sha256 text, p_reason text)
RETURNS bigint LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    account record;
    assignment_id bigint;
BEGIN
    IF p_reason IS NULL OR length(btrim(p_reason)) < 5 THEN
        RAISE EXCEPTION 'a recorded reason of at least five characters is required';
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('ops:representative', 0::bigint));
    SELECT id, kakao_provider_key INTO account
      FROM public.operator_account WHERE id = p_operator_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'operator % does not exist', p_operator_id;
    END IF;
    IF NOT public.ops_representative_eligible(p_operator_id) THEN
        RAISE EXCEPTION 'operator % is not an active, non-system operator with enrolled MFA', p_operator_id;
    END IF;
    IF p_expected_provider_key_sha256 IS NULL
       OR encode(sha256(convert_to(account.kakao_provider_key, 'UTF8')), 'hex')
          IS DISTINCT FROM lower(btrim(p_expected_provider_key_sha256)) THEN
        RAISE EXCEPTION 'identity marker does not match operator %', p_operator_id;
    END IF;
    IF EXISTS (SELECT FROM public.operator_role_assignment
                WHERE operator_account_id = p_operator_id AND role = 'REPRESENTATIVE') THEN
        RAISE EXCEPTION 'operator % already holds the representative role', p_operator_id;
    END IF;
    INSERT INTO public.operator_role_assignment (operator_account_id, role, assigned_at)
    VALUES (p_operator_id, 'REPRESENTATIVE', pg_catalog.now())
    RETURNING id INTO assignment_id;
    INSERT INTO public.ops_audit_log (operator_account_id, action_type, target_type, target_id, detail)
    VALUES (p_operator_id, 'OPERATOR_REPRESENTATIVE_ASSIGNED_BY_MIGRATOR', 'OPERATOR', p_operator_id,
            format('db_role=%s reason=%s', session_user, btrim(p_reason)));
    RETURN assignment_id;
END;
$$;

-- 8. 대표의 지정·회수. 운영 실행 계정이 소유자 권한으로 대표 역할 행 하나만 바꾸고 감사 기록 한 건을 함께 남긴다.
--    DB는 호출한 사람을 인증하지 못한다. 실제 행위자 확인(로그인 세션 주체, 5분 재인증, 활성 대표 여부)은 앱이 하고,
--    함수는 넘겨받은 행위자 ID가 지금 활성 대표인지와 대상 자격만 다시 확인한다. 함수 실행 권한은 운영 실행 계정에만 있다.
CREATE FUNCTION ops_grant_representative(p_actor_id bigint, p_target_id bigint, p_reason text)
RETURNS bigint LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    assignment_id bigint;
BEGIN
    IF p_reason IS NULL OR btrim(p_reason) = '' THEN
        RAISE EXCEPTION USING ERRCODE = '22023', MESSAGE = 'a recorded reason is required';
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('ops:representative', 0::bigint));
    PERFORM 1 FROM public.operator_account WHERE id = p_target_id FOR UPDATE;
    IF NOT public.ops_is_active_representative(p_actor_id) THEN
        RAISE EXCEPTION USING ERRCODE = '42501', MESSAGE = 'the given actor id is not an active representative';
    END IF;
    IF NOT public.ops_representative_eligible(p_target_id) THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'the target is not eligible for the representative role';
    END IF;
    IF EXISTS (SELECT FROM public.operator_role_assignment
                WHERE operator_account_id = p_target_id AND role = 'REPRESENTATIVE') THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'the target already holds the representative role';
    END IF;
    INSERT INTO public.operator_role_assignment (operator_account_id, role, assigned_at)
    VALUES (p_target_id, 'REPRESENTATIVE', pg_catalog.now())
    RETURNING id INTO assignment_id;
    INSERT INTO public.ops_audit_log (operator_account_id, action_type, target_type, target_id, detail)
    VALUES (p_actor_id, 'OPERATOR_REPRESENTATIVE_GRANTED', 'OPERATOR', p_target_id,
            pg_catalog.format('reason=%s db_role=%s', pg_catalog.btrim(p_reason), session_user));
    RETURN assignment_id;
END;
$$;

CREATE FUNCTION ops_revoke_representative(p_actor_id bigint, p_target_id bigint, p_reason text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF p_reason IS NULL OR btrim(p_reason) = '' THEN
        RAISE EXCEPTION USING ERRCODE = '22023', MESSAGE = 'a recorded reason is required';
    END IF;
    PERFORM pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('ops:representative', 0::bigint));
    PERFORM 1 FROM public.operator_account WHERE id = p_target_id FOR UPDATE;
    IF NOT public.ops_is_active_representative(p_actor_id) THEN
        RAISE EXCEPTION USING ERRCODE = '42501', MESSAGE = 'the given actor id is not an active representative';
    END IF;
    DELETE FROM public.operator_role_assignment
     WHERE operator_account_id = p_target_id AND role = 'REPRESENTATIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'the target does not hold the representative role';
    END IF;
    INSERT INTO public.ops_audit_log (operator_account_id, action_type, target_type, target_id, detail)
    VALUES (p_actor_id, 'OPERATOR_REPRESENTATIVE_REVOKED', 'OPERATOR', p_target_id,
            pg_catalog.format('reason=%s db_role=%s', pg_catalog.btrim(p_reason), session_user));
END;
$$;

-- 9. 실행 권한. PUBLIC에서 모두 회수한다. 분리 실행 계정의 권한은 deploy/db-runtime/apply-v62.sql이 준다
--    (확인 함수는 두 실행 계정, 지정·회수 함수는 운영 실행 계정만). 기존 단일 실행 계정(sairo_app)은 소유자가 아니므로
--    아래에서 확인·지정·회수 함수만 직접 허용한다. 최초 지정·자격 확인 함수는 어떤 실행 계정도 받지 않는다.
REVOKE ALL ON FUNCTION ops_is_active_representative(bigint) FROM PUBLIC;
REVOKE ALL ON FUNCTION ops_representative_eligible(bigint) FROM PUBLIC;
REVOKE ALL ON FUNCTION ops_assign_representative(bigint, text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION ops_grant_representative(bigint, bigint, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION ops_revoke_representative(bigint, bigint, text) FROM PUBLIC;

DO $$
DECLARE
    runtime_role text;
BEGIN
    FOREACH runtime_role IN ARRAY ARRAY['sairo_app', 'sairo_member_runtime', 'sairo_operator_runtime'] LOOP
        IF EXISTS (SELECT FROM pg_roles WHERE rolname = runtime_role) AND runtime_role <> current_user THEN
            EXECUTE format('REVOKE ALL ON FUNCTION public.ops_assign_representative(bigint, text, text) FROM %I',
                           runtime_role);
            EXECUTE format('REVOKE ALL ON FUNCTION public.ops_representative_eligible(bigint) FROM %I',
                           runtime_role);
        END IF;
    END LOOP;
    -- 기존 단일 실행 계정(sairo_app)은 객체 소유자가 아니고 소유자 역할의 구성원도 아니다.
    -- 승인 트리거가 결정 때마다 활성 대표 확인 함수를 부르고, 대표 지정·회수는 앱이 이 계정으로 부르므로
    -- PUBLIC 회수 뒤에도 이 세 함수만 직접 허용한다. 최초 지정·자격 확인 함수는 계속 허용하지 않는다.
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_app') AND current_user <> 'sairo_app' THEN
        GRANT EXECUTE ON FUNCTION public.ops_is_active_representative(bigint) TO sairo_app;
        GRANT EXECUTE ON FUNCTION public.ops_grant_representative(bigint, bigint, text) TO sairo_app;
        GRANT EXECUTE ON FUNCTION public.ops_revoke_representative(bigint, bigint, text) TO sairo_app;
    END IF;
END;
$$;

COMMENT ON FUNCTION ops_is_active_representative(bigint) IS
    '활성 대표 여부만 돌려준다. 트리거가 실행 계정과 무관하게 같은 판단을 하도록 소유자 권한으로 읽는다';
COMMENT ON FUNCTION ops_representative_eligible(bigint) IS
    '대표 지정 가능 계정: 활성, 2차 인증 등록, 시스템 계정 아님';
COMMENT ON FUNCTION ops_assign_representative(bigint, text, text) IS
    '대표 권한 최초 지정·복구용. 마이그레이터만 실행하며 운영자 ID와 카카오 식별값 SHA-256이 같아야 한다';
COMMENT ON FUNCTION ops_grant_representative(bigint, bigint, text) IS
    '대표 역할 행 추가와 감사 기록. 실제 행위자 확인은 앱이 하고, 함수는 넘겨받은 행위자 ID가 활성 대표인지와 대상 자격만 확인한다. 운영 실행 계정만 실행한다';
COMMENT ON FUNCTION ops_revoke_representative(bigint, bigint, text) IS
    '대표 역할 행 삭제와 감사 기록. 실제 행위자 확인은 앱이 하고, 함수는 넘겨받은 행위자 ID가 활성 대표인지만 확인한다. 마지막 활성 대표는 연속성 트리거가 지킨다';
COMMENT ON FUNCTION ops_guard_distinct_decider() IS
    '요청자·제안자와 승인자가 같으면 그 시점의 활성 대표일 때만 허용한다';
COMMENT ON FUNCTION ops_guard_representative_row_writer() IS
    '대표 역할 행은 테이블 소유자 권한(마이그레이터·대표 함수)으로만 바뀐다';
COMMENT ON FUNCTION ops_guard_representative_continuity() IS
    '마지막 활성 대표의 역할 회수·계정 비활성화를 막는다';
