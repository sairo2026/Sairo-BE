-- 출시 유료 프로모션(첫 1개월 할인 결제 뒤 추가 무료 개월)과 기존 무료 혜택 신규 발급 일시 중지.
-- 이 파일은 앞으로만 적용한다. 운영 V53 데이터(내부 시험 구독 2건, 정액 계약·가격판 없음)에 V54~V60을 먼저 적용한 뒤 실행해도 기존 행을 바꾸지 않는다.

-- 1. 정책 승인 규칙을 한곳에 둔다. 이 마이그레이션이 만드는 두 정책 표는 이 함수로만 승인자를 판정한다.
CREATE FUNCTION billing_promotion_approval_allowed(proposer bigint, approver bigint)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT proposer IS NOT NULL AND approver IS NOT NULL AND proposer <> approver;
$$;

COMMENT ON FUNCTION billing_promotion_approval_allowed(bigint, bigint) IS '출시 유료 프로모션 정책과 특별 혜택 발급 제어 개정의 승인자 판정 규칙이다. 지금은 제안자와 다른 운영자만 승인할 수 있다. 승인 권한 모델이 바뀌면 이 함수와 같은 이름의 서비스 규칙만 바꾼다.';

-- 2. 기존 일반 무료 정책(V55)의 신규 발급을 대표 지시로 일시 중지한다. 개정은 지우지 않고 PAUSE 개정을 덧붙인다.
DO $$
DECLARE
    target record;
    dropped integer := 0;
BEGIN
    FOR target IN
        SELECT conname FROM pg_constraint
         WHERE conrelid = 'billing_launch_promotion_policy_revision'::regclass AND contype = 'c'
           AND pg_get_constraintdef(oid) LIKE '%id = 1%'
    LOOP
        EXECUTE format('ALTER TABLE billing_launch_promotion_policy_revision DROP CONSTRAINT %I',
                       target.conname);
        dropped := dropped + 1;
    END LOOP;
    IF dropped <> 1 THEN
        RAISE EXCEPTION 'expected the V55 initial approval check, found %', dropped;
    END IF;
END;
$$;

ALTER TABLE billing_launch_promotion_policy_revision
    ADD CONSTRAINT ck_launch_policy_revision_approval_pair CHECK (
        (approved_at IS NULL) = (approved_by_operator_id IS NULL)
        OR (proposed_by_operator_id IS NULL AND approved_by_operator_id IS NULL
            AND approved_at IS NOT NULL
            AND (id = 1 OR evidence_reference = 'REPRESENTATIVE_DIRECTIVE_20261206')));

ALTER TABLE billing_launch_promotion_policy_revision
    DISABLE TRIGGER billing_guard_launch_promotion_policy_revision;

INSERT INTO billing_launch_promotion_policy_revision
    (action, effective_at, joined_from, joined_through, free_months, evidence_reference,
     public_title, public_description, internal_description, capacity, proposed_at, approved_at)
SELECT 'PAUSE',
       greatest(transaction_timestamp(), latest.point + interval '1 millisecond'),
       latest.joined_from, latest.joined_through, latest.free_months,
       'REPRESENTATIVE_DIRECTIVE_20261206', latest.public_title, latest.public_description,
       '대표 지시(2026-12-06)로 일반 무료 혜택의 신규 발급을 일시 중지한다. 이미 기록된 혜택과 약속은 그대로 유지하며 운영자가 재개할 수 있다.',
       latest.capacity, transaction_timestamp(), transaction_timestamp()
  FROM (
      SELECT p.*,
             CASE WHEN p.proposed_by_operator_id IS NULL THEN p.effective_at
                  ELSE greatest(p.effective_at, p.approved_at) END AS point
        FROM billing_launch_promotion_policy_revision p
       WHERE p.approved_at IS NOT NULL
       ORDER BY point DESC, p.id DESC
       LIMIT 1
  ) latest
 WHERE latest.action IN ('SCHEDULE', 'RESUME', 'EXTEND');

ALTER TABLE billing_launch_promotion_policy_revision
    ENABLE TRIGGER billing_guard_launch_promotion_policy_revision;

-- 3. 특별 혜택(인터뷰 6개월·발굴 3개월) 신규 대상 제안의 발급 제어. 이미 제안·승인된 대상은 그대로 승인·적용할 수 있다.
CREATE TABLE billing_promotion_issuance_revision (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    program_code text NOT NULL CHECK (program_code = 'SPECIAL_FREE'),
    action text NOT NULL CHECK (action IN ('PAUSE', 'RESUME')),
    effective_at timestamptz NOT NULL,
    evidence_reference varchar(200) NOT NULL
        CHECK (length(btrim(evidence_reference)) BETWEEN 1 AND 200),
    internal_description varchar(1000)
        CHECK (internal_description IS NULL OR length(btrim(internal_description)) BETWEEN 1 AND 1000),
    proposed_by_operator_id bigint REFERENCES operator_account(id),
    proposed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    approved_by_operator_id bigint REFERENCES operator_account(id),
    approved_at timestamptz,
    CONSTRAINT ck_promotion_issuance_approval_pair CHECK (
        (approved_at IS NULL) = (approved_by_operator_id IS NULL)
        OR (proposed_by_operator_id IS NULL AND approved_by_operator_id IS NULL
            AND approved_at IS NOT NULL AND evidence_reference = 'REPRESENTATIVE_DIRECTIVE_20261206'))
);

CREATE UNIQUE INDEX uq_promotion_issuance_effective_at
    ON billing_promotion_issuance_revision (program_code, effective_at) WHERE approved_at IS NOT NULL;

CREATE FUNCTION billing_guard_promotion_issuance_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.proposed_by_operator_id IS NULL OR NEW.approved_at IS NOT NULL
           OR NEW.approved_by_operator_id IS NOT NULL THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'issuance revision requires an operator proposal';
        END IF;
        NEW.proposed_at := clock_timestamp();
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.approved_at IS NOT NULL
           OR NOT billing_promotion_approval_allowed(OLD.proposed_by_operator_id, NEW.approved_by_operator_id)
           OR (to_jsonb(NEW) - ARRAY['approved_by_operator_id', 'approved_at'])
              <> (to_jsonb(OLD) - ARRAY['approved_by_operator_id', 'approved_at']) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'only independent issuance approval is allowed';
        END IF;
        NEW.approved_at := clock_timestamp();
    ELSE
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'issuance revisions are durable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_promotion_issuance_revision
BEFORE INSERT OR UPDATE OR DELETE ON billing_promotion_issuance_revision
FOR EACH ROW EXECUTE FUNCTION billing_guard_promotion_issuance_revision();

ALTER TABLE billing_promotion_issuance_revision DISABLE TRIGGER billing_guard_promotion_issuance_revision;
INSERT INTO billing_promotion_issuance_revision
    (program_code, action, effective_at, evidence_reference, internal_description, proposed_at,
     approved_at)
VALUES ('SPECIAL_FREE', 'PAUSE', transaction_timestamp(), 'REPRESENTATIVE_DIRECTIVE_20261206',
        '대표 지시(2026-12-06)로 특별 무료 혜택의 신규 대상 제안을 일시 중지한다. 이미 제안·승인된 대상과 기록된 혜택은 그대로 유지한다.',
        transaction_timestamp(), transaction_timestamp());
ALTER TABLE billing_promotion_issuance_revision ENABLE TRIGGER billing_guard_promotion_issuance_revision;

CREATE FUNCTION billing_promotion_issuance_paused(program text, at timestamptz)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT COALESCE((
        SELECT r.action = 'PAUSE'
          FROM billing_promotion_issuance_revision r
         WHERE r.program_code = program AND r.approved_at IS NOT NULL
           AND CASE WHEN r.proposed_by_operator_id IS NULL THEN r.effective_at
                    ELSE greatest(r.effective_at, r.approved_at) END <= at
         ORDER BY CASE WHEN r.proposed_by_operator_id IS NULL THEN r.effective_at
                       ELSE greatest(r.effective_at, r.approved_at) END DESC, r.id DESC
         LIMIT 1), false);
$$;

CREATE FUNCTION billing_guard_special_promotion_issuance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF billing_promotion_issuance_paused('SPECIAL_FREE', clock_timestamp()) THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'special launch promotion issuance is paused';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_special_promotion_issuance
BEFORE INSERT ON billing_launch_promotion_target
FOR EACH ROW EXECUTE FUNCTION billing_guard_special_promotion_issuance();

-- 4. 출시 유료 프로모션 정책. 개정은 지우거나 고치지 않고 새 개정을 제안·승인해 바꾼다.
CREATE TABLE billing_launch_paid_promotion_policy_revision (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    program_code varchar(40) NOT NULL CHECK (program_code ~ '^[A-Z][A-Z0-9_]{2,39}$'),
    action text NOT NULL CHECK (action IN ('SCHEDULE', 'REVISE', 'PAUSE', 'RESUME', 'EXTEND', 'END')),
    effective_at timestamptz NOT NULL,
    application_starts_at timestamptz NOT NULL,
    application_ends_at timestamptz NOT NULL,
    first_payment_discount_percent integer NOT NULL
        CHECK (first_payment_discount_percent BETWEEN 1 AND 90),
    free_months_after_first_payment integer NOT NULL
        CHECK (free_months_after_first_payment BETWEEN 0 AND 12),
    eligible_plan_codes text[] NOT NULL
        CHECK (cardinality(eligible_plan_codes) BETWEEN 1 AND 3
               AND eligible_plan_codes <@ ARRAY['PERSONAL', 'PRO', 'BUSINESS']::text[]),
    capacity integer CHECK (capacity IS NULL OR capacity BETWEEN 1 AND 100000),
    first_payment_deadline_at timestamptz,
    exclude_special_targets boolean NOT NULL DEFAULT true,
    public_visible boolean NOT NULL DEFAULT false,
    public_title varchar(80)
        CHECK (public_title IS NULL OR length(btrim(public_title)) BETWEEN 1 AND 80),
    public_description varchar(500)
        CHECK (public_description IS NULL OR length(btrim(public_description)) BETWEEN 1 AND 500),
    internal_description varchar(1000)
        CHECK (internal_description IS NULL OR length(btrim(internal_description)) BETWEEN 1 AND 1000),
    evidence_reference varchar(200) NOT NULL
        CHECK (length(btrim(evidence_reference)) BETWEEN 1 AND 200),
    proposed_by_operator_id bigint REFERENCES operator_account(id),
    proposed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    approved_by_operator_id bigint REFERENCES operator_account(id),
    approved_at timestamptz,
    CONSTRAINT ck_launch_paid_policy_window CHECK (application_ends_at > application_starts_at),
    CONSTRAINT ck_launch_paid_policy_deadline CHECK (
        first_payment_deadline_at IS NULL OR first_payment_deadline_at >= application_ends_at),
    CONSTRAINT ck_launch_paid_policy_approval_pair CHECK (
        (approved_at IS NULL) = (approved_by_operator_id IS NULL)
        OR (proposed_by_operator_id IS NULL AND approved_by_operator_id IS NULL
            AND approved_at IS NOT NULL AND evidence_reference = 'REPRESENTATIVE_DIRECTIVE_20261206'))
);

CREATE UNIQUE INDEX uq_launch_paid_policy_effective_at
    ON billing_launch_paid_promotion_policy_revision (program_code, effective_at)
    WHERE approved_at IS NOT NULL;

CREATE FUNCTION billing_guard_launch_paid_promotion_policy_revision() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.proposed_by_operator_id IS NULL OR NEW.approved_at IS NOT NULL
           OR NEW.approved_by_operator_id IS NOT NULL THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'policy revision requires an operator proposal';
        END IF;
        NEW.proposed_at := clock_timestamp();
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.approved_at IS NOT NULL
           OR NOT billing_promotion_approval_allowed(OLD.proposed_by_operator_id, NEW.approved_by_operator_id)
           OR (to_jsonb(NEW) - ARRAY['approved_by_operator_id', 'approved_at'])
              <> (to_jsonb(OLD) - ARRAY['approved_by_operator_id', 'approved_at']) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'only independent policy approval is allowed';
        END IF;
        PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-paid-promotion:' || OLD.program_code, 0));
        NEW.approved_at := clock_timestamp();
    ELSE
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'policy revisions are durable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_launch_paid_promotion_policy_revision
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_paid_promotion_policy_revision
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_paid_promotion_policy_revision();

ALTER TABLE billing_launch_paid_promotion_policy_revision
    DISABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision;
INSERT INTO billing_launch_paid_promotion_policy_revision
    (program_code, action, effective_at, application_starts_at, application_ends_at,
     first_payment_discount_percent, free_months_after_first_payment, eligible_plan_codes,
     capacity, first_payment_deadline_at, exclude_special_targets, public_visible,
     internal_description, evidence_reference, proposed_at, approved_at)
VALUES ('LAUNCH_PAID_DEC_2026', 'SCHEDULE', '2026-12-06 15:00:00+00',
        '2026-12-06 15:00:00+00', '2026-12-31 15:00:00+00', 50, 3,
        ARRAY['PERSONAL', 'PRO', 'BUSINESS']::text[], NULL, NULL, true, true,
        '대표 확정(2026-12-06) 출시 유료 프로모션: 2026-12-07 00:00부터 2026-12-31 23:59:59(KST)까지 신청, 첫 1개월 정상 요금 50% 할인 결제, 첫 유료 기간 종료 뒤 3개월 무료, 이후 계약 가격판의 정상 요금 자동 갱신. 가입비 없음.',
        'REPRESENTATIVE_DIRECTIVE_20261206', transaction_timestamp(), transaction_timestamp());
ALTER TABLE billing_launch_paid_promotion_policy_revision
    ENABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision;

CREATE FUNCTION billing_launch_paid_promotion_effective_revision(program text, at timestamptz)
RETURNS bigint LANGUAGE sql STABLE AS $$
    SELECT r.id
      FROM billing_launch_paid_promotion_policy_revision r
     WHERE r.program_code = program AND r.approved_at IS NOT NULL
       AND CASE WHEN r.proposed_by_operator_id IS NULL THEN r.effective_at
                ELSE greatest(r.effective_at, r.approved_at) END <= at
     ORDER BY CASE WHEN r.proposed_by_operator_id IS NULL THEN r.effective_at
                   ELSE greatest(r.effective_at, r.approved_at) END DESC, r.id DESC
     LIMIT 1;
$$;

-- 5. 정액 계약에 출시 유료 프로모션 계약 유형과 혜택 조건 스냅샷을 더한다. 계약은 V54 트리거로 계속 불변이다.
DO $$
DECLARE
    target record;
    dropped integer := 0;
BEGIN
    FOR target IN
        SELECT conname FROM pg_constraint
         WHERE conrelid = 'billing_flat_rate_contract'::regclass AND contype = 'c'
           AND (conname IN ('ck_billing_flat_rate_contract_kind_terms',
                            'ck_billing_flat_rate_contract_statement_version')
                OR (pg_get_constraintdef(oid) LIKE '%GENERAL_FIRST_PAID%'
                    AND pg_get_constraintdef(oid) NOT LIKE '%AWAITING%'))
    LOOP
        EXECUTE format('ALTER TABLE billing_flat_rate_contract DROP CONSTRAINT %I', target.conname);
        dropped := dropped + 1;
    END LOOP;
    IF dropped <> 3 THEN
        RAISE EXCEPTION 'expected the contract kind, kind terms and statement checks, found %', dropped;
    END IF;
END;
$$;

ALTER TABLE billing_flat_rate_contract
    ADD COLUMN promotion_policy_revision_id bigint
        REFERENCES billing_launch_paid_promotion_policy_revision(id),
    ADD COLUMN promotion_discount_percent integer,
    ADD COLUMN promotion_first_amount_won bigint,
    ADD COLUMN promotion_first_vat_amount_won bigint,
    ADD COLUMN promotion_free_months integer,
    ADD COLUMN promotion_first_payment_deadline_at timestamptz,
    ADD CONSTRAINT ck_billing_flat_rate_contract_kind
        CHECK (kind IN ('LAUNCH_TRIAL_CONTINUATION', 'GENERAL_FIRST_PAID', 'LAUNCH_PAID_PROMOTION')),
    ADD CONSTRAINT ck_billing_flat_rate_contract_statement_version
        CHECK (statement_version IN ('FLAT_RATE_CONTRACT_V1', 'FLAT_RATE_CONTRACT_V2',
                                     'LAUNCH_PAID_PROMOTION_CONTRACT_V1')),
    ADD CONSTRAINT ck_billing_flat_rate_contract_kind_terms CHECK (
        (kind = 'LAUNCH_TRIAL_CONTINUATION' AND status = 'AWAITING_CHARGE_APPROVAL'
            AND seat_revision IS NOT NULL AND first_charge_eligible_at IS NOT NULL
            AND statement_version <> 'LAUNCH_PAID_PROMOTION_CONTRACT_V1')
        OR (kind = 'GENERAL_FIRST_PAID' AND status = 'AWAITING_PAID_ELIGIBILITY_APPROVAL'
            AND seat_revision IS NULL AND first_charge_eligible_at IS NULL
            AND statement_version <> 'LAUNCH_PAID_PROMOTION_CONTRACT_V1')
        OR (kind = 'LAUNCH_PAID_PROMOTION' AND status = 'AWAITING_PROMOTION_FIRST_PAYMENT'
            AND seat_revision IS NULL AND first_charge_eligible_at IS NULL
            AND statement_version = 'LAUNCH_PAID_PROMOTION_CONTRACT_V1')),
    ADD CONSTRAINT ck_billing_flat_rate_contract_promotion_terms CHECK (
        (kind <> 'LAUNCH_PAID_PROMOTION'
            AND promotion_policy_revision_id IS NULL AND promotion_discount_percent IS NULL
            AND promotion_first_amount_won IS NULL AND promotion_first_vat_amount_won IS NULL
            AND promotion_free_months IS NULL AND promotion_first_payment_deadline_at IS NULL)
        OR (kind = 'LAUNCH_PAID_PROMOTION'
            AND promotion_policy_revision_id IS NOT NULL
            AND promotion_discount_percent BETWEEN 1 AND 90
            AND promotion_free_months BETWEEN 0 AND 12
            AND promotion_first_amount_won = (monthly_amount_won * (100 - promotion_discount_percent)) / 100
            AND promotion_first_amount_won >= 100
            AND promotion_first_vat_amount_won = round(promotion_first_amount_won::numeric * vat_rate_bp
                                                       / (10000 + vat_rate_bp))::bigint));

-- 6. 등록 신원별 혜택 1회 기록. 사무소를 닫고 같은 등록번호로 다시 가입해도 다시 받을 수 없다.
CREATE TABLE billing_launch_paid_promotion_claim (
    contract_id uuid PRIMARY KEY REFERENCES billing_flat_rate_contract(id),
    office_id bigint NOT NULL UNIQUE REFERENCES office(id),
    program_code varchar(40) NOT NULL,
    registration_authority varchar(100) NOT NULL,
    real_estate_license_number varchar(30) NOT NULL,
    claimed_at timestamptz NOT NULL
);

CREATE INDEX ix_launch_paid_promotion_claim_identity
    ON billing_launch_paid_promotion_claim (registration_authority, real_estate_license_number);

-- 첫 결제 전 철회 기록. 철회한 계약은 정원과 등록 신원 1회 판정에서 빠지고, 사무소는 기존 결제 경로로 돌아간다.
-- 계약 행은 불변이므로 지우지 않고 이 기록으로 효력을 끝낸다.
CREATE TABLE billing_launch_paid_promotion_withdrawal (
    contract_id uuid PRIMARY KEY REFERENCES billing_flat_rate_contract(id),
    office_id bigint NOT NULL UNIQUE REFERENCES office(id),
    reason text NOT NULL CHECK (reason IN ('OWNER_REQUEST', 'OPERATOR_DECISION')),
    withdrawn_by_membership_id bigint,
    withdrawn_by_user_id bigint REFERENCES app_user(id),
    withdrawn_by_operator_id bigint REFERENCES operator_account(id),
    note varchar(500) CHECK (note IS NULL OR length(btrim(note)) BETWEEN 1 AND 500),
    withdrawn_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT ck_launch_paid_withdrawal_actor CHECK (
        (reason = 'OWNER_REQUEST' AND withdrawn_by_membership_id IS NOT NULL
            AND withdrawn_by_user_id IS NOT NULL AND withdrawn_by_operator_id IS NULL)
        OR (reason = 'OPERATOR_DECISION' AND withdrawn_by_operator_id IS NOT NULL
            AND withdrawn_by_membership_id IS NULL AND withdrawn_by_user_id IS NULL
            AND note IS NOT NULL))
);

CREATE FUNCTION billing_launch_paid_promotion_withdrawn(target_contract uuid)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM billing_launch_paid_promotion_withdrawal w WHERE w.contract_id = target_contract);
$$;

CREATE FUNCTION billing_guard_launch_paid_promotion_claim() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch paid promotion claim is durable';
    END IF;
    -- 같은 등록 신원은 철회하지 않은 신청을 하나만 가진다.
    PERFORM pg_advisory_xact_lock(hashtextextended(
        'billing:launch-paid-promotion-identity:' || NEW.registration_authority || ':'
            || NEW.real_estate_license_number, 0));
    IF EXISTS (
        SELECT FROM billing_launch_paid_promotion_claim x
         WHERE (x.registration_authority, x.real_estate_license_number)
               = (NEW.registration_authority, NEW.real_estate_license_number)
           AND NOT billing_launch_paid_promotion_withdrawn(x.contract_id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23505', MESSAGE = 'registration already holds the launch paid promotion';
    END IF;
    IF NOT EXISTS (
        SELECT FROM billing_flat_rate_contract c
          JOIN office o ON o.id = c.office_id
          JOIN billing_launch_paid_promotion_policy_revision p ON p.id = c.promotion_policy_revision_id
         WHERE c.id = NEW.contract_id AND c.office_id = NEW.office_id
           AND c.kind = 'LAUNCH_PAID_PROMOTION' AND p.program_code = NEW.program_code
           AND c.confirmed_at = NEW.claimed_at
           AND (o.registration_authority, o.real_estate_license_number)
               = (NEW.registration_authority, NEW.real_estate_license_number)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch paid promotion claim does not match its contract';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_launch_paid_promotion_claim
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_paid_promotion_claim
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_paid_promotion_claim();

CREATE FUNCTION billing_record_launch_paid_promotion_claim() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO billing_launch_paid_promotion_claim
        (contract_id, office_id, program_code, registration_authority, real_estate_license_number,
         claimed_at)
    SELECT NEW.id, NEW.office_id, p.program_code, o.registration_authority,
           o.real_estate_license_number, NEW.confirmed_at
      FROM office o
      JOIN billing_launch_paid_promotion_policy_revision p ON p.id = NEW.promotion_policy_revision_id
     WHERE o.id = NEW.office_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch paid promotion claim does not match its contract';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER billing_record_launch_paid_promotion_claim
AFTER INSERT ON billing_flat_rate_contract
FOR EACH ROW WHEN (NEW.kind = 'LAUNCH_PAID_PROMOTION')
EXECUTE FUNCTION billing_record_launch_paid_promotion_claim();

-- 7. 자격 판단. 서비스와 DB 트리거가 같은 함수를 쓴다.
CREATE FUNCTION billing_launch_paid_promotion_office_eligible(
    target_office bigint, exclude_special boolean, at timestamptz)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM office o
          JOIN subscription s ON s.office_id = o.id
         WHERE o.id = target_office AND o.closed_at IS NULL
           AND EXISTS (
               SELECT FROM office_registration r
                WHERE r.resulting_office_id = o.id AND r.status = 'APPROVED'
                  AND r.reviewed_at IS NOT NULL AND r.reviewed_at <= at
                  AND (r.registration_authority, r.real_estate_license_number)
                      = (o.registration_authority, o.real_estate_license_number))
           AND s.status = 'PRE_PAYMENT' AND s.promotion_campaign_id IS NULL
           AND s.current_period_start IS NULL AND s.cycle_anchor_at IS NULL AND s.ended_at IS NULL
           AND s.trial_started_at IS NULL
           AND NOT EXISTS (
               SELECT FROM billing_launch_paid_promotion_claim c
                WHERE (c.registration_authority, c.real_estate_license_number)
                      = (o.registration_authority, o.real_estate_license_number)
                  AND NOT billing_launch_paid_promotion_withdrawn(c.contract_id))
           AND NOT EXISTS (
               SELECT FROM billing_launch_promotion_enrollment e
                WHERE (e.office_id = o.id
                       OR (e.registration_authority, e.real_estate_license_number)
                          = (o.registration_authority, o.real_estate_license_number))
                  AND e.offer <> 'NONE')
           AND NOT EXISTS (SELECT FROM billing_launch_trial_entitlement WHERE office_id = o.id)
           AND NOT EXISTS (SELECT FROM promotion_grant WHERE office_id = o.id)
           AND NOT EXISTS (SELECT FROM billing_start_customer_agreement WHERE office_id = o.id)
           AND NOT EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = o.id)
           AND NOT EXISTS (SELECT FROM billing_flat_rate_contract WHERE office_id = o.id)
           AND NOT EXISTS (
               SELECT FROM billing_invoice i
                WHERE i.invoice_kind = 'SUBSCRIPTION' AND (i.office_id = o.id OR i.subscription_id = s.id))
           AND NOT EXISTS (SELECT FROM subscription_purchase_consent pc WHERE pc.subscription_id = s.id)
           AND (NOT exclude_special OR NOT EXISTS (
               SELECT FROM billing_launch_promotion_target t
                WHERE (t.registration_authority, t.real_estate_license_number)
                      = (o.registration_authority, o.real_estate_license_number))));
$$;

CREATE FUNCTION billing_launch_paid_promotion_contract_valid(c billing_flat_rate_contract)
RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE
    -- 회원 실행 계정은 내부 설명 칸을 읽을 수 없으므로 필요한 칸만 고른다.
    program varchar(40);
    policy_action text;
    starts_at timestamptz;
    ends_at timestamptz;
    discount integer;
    free_months integer;
    plans text[];
    policy_capacity integer;
    deadline timestamptz;
    exclude_special boolean;
    issued bigint;
BEGIN
    SELECT p.program_code, p.action, p.application_starts_at, p.application_ends_at,
           p.first_payment_discount_percent, p.free_months_after_first_payment,
           p.eligible_plan_codes, p.capacity, p.first_payment_deadline_at, p.exclude_special_targets
      INTO program, policy_action, starts_at, ends_at, discount, free_months, plans,
           policy_capacity, deadline, exclude_special
      FROM billing_launch_paid_promotion_policy_revision p
     WHERE p.id = c.promotion_policy_revision_id;
    IF NOT FOUND THEN
        RETURN false;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-paid-promotion:' || program, 0));
    IF c.promotion_policy_revision_id IS DISTINCT FROM
           billing_launch_paid_promotion_effective_revision(program, c.confirmed_at)
       OR policy_action NOT IN ('SCHEDULE', 'REVISE', 'RESUME', 'EXTEND')
       OR c.confirmed_at < starts_at
       OR c.confirmed_at >= ends_at
       OR NOT (c.plan_code = ANY (plans))
       OR c.promotion_discount_percent <> discount
       OR c.promotion_free_months <> free_months
       OR c.promotion_first_payment_deadline_at IS DISTINCT FROM deadline THEN
        RETURN false;
    END IF;
    IF policy_capacity IS NOT NULL THEN
        SELECT count(*) INTO issued
          FROM billing_launch_paid_promotion_claim x
         WHERE x.program_code = program AND NOT billing_launch_paid_promotion_withdrawn(x.contract_id);
        IF issued >= policy_capacity THEN
            RETURN false;
        END IF;
    END IF;
    RETURN billing_launch_paid_promotion_office_eligible(c.office_id, exclude_special, c.confirmed_at);
END;
$$;

-- 8. 첫 할인 결제 성공으로 생기는 혜택 기록. 결제 성공과 같은 트랜잭션에서만 쓴다.
CREATE TABLE billing_launch_paid_promotion_benefit (
    contract_id uuid PRIMARY KEY REFERENCES billing_flat_rate_contract(id),
    office_id bigint NOT NULL UNIQUE REFERENCES office(id),
    subscription_id bigint NOT NULL REFERENCES subscription(id),
    first_invoice_id bigint NOT NULL UNIQUE REFERENCES billing_invoice(id),
    normal_monthly_amount_won bigint NOT NULL CHECK (normal_monthly_amount_won >= 100),
    first_payment_amount_won bigint NOT NULL CHECK (first_payment_amount_won >= 100),
    discount_amount_won bigint NOT NULL CHECK (discount_amount_won >= 0),
    free_months integer NOT NULL CHECK (free_months BETWEEN 0 AND 12),
    free_benefit_amount_won bigint NOT NULL CHECK (free_benefit_amount_won >= 0),
    paid_period_starts_at timestamptz NOT NULL,
    paid_period_ends_at timestamptz NOT NULL,
    free_period_ends_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL,
    CONSTRAINT ck_launch_paid_benefit_amounts CHECK (
        discount_amount_won = normal_monthly_amount_won - first_payment_amount_won
        AND free_benefit_amount_won = normal_monthly_amount_won * free_months),
    CONSTRAINT ck_launch_paid_benefit_periods CHECK (
        paid_period_ends_at > paid_period_starts_at AND free_period_ends_at >= paid_period_ends_at)
);

CREATE FUNCTION billing_guard_launch_paid_promotion_benefit() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    contract billing_flat_rate_contract%ROWTYPE;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch paid promotion benefit is immutable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    SELECT * INTO contract FROM billing_flat_rate_contract WHERE id = NEW.contract_id;
    IF NOT FOUND
       OR contract.kind <> 'LAUNCH_PAID_PROMOTION' OR contract.office_id <> NEW.office_id
       OR EXISTS (SELECT FROM billing_launch_paid_promotion_withdrawal w WHERE w.contract_id = contract.id)
       OR NEW.normal_monthly_amount_won <> contract.monthly_amount_won
       OR NEW.first_payment_amount_won <> contract.promotion_first_amount_won
       OR NEW.free_months <> contract.promotion_free_months
       OR NEW.paid_period_ends_at <> ((NEW.paid_period_starts_at AT TIME ZONE 'Asia/Seoul')
                                      + interval '1 month') AT TIME ZONE 'Asia/Seoul'
       OR NEW.free_period_ends_at <> ((NEW.paid_period_starts_at AT TIME ZONE 'Asia/Seoul')
                                      + make_interval(months => 1 + contract.promotion_free_months))
                                     AT TIME ZONE 'Asia/Seoul'
       OR NOT EXISTS (
            SELECT FROM billing_invoice i
              JOIN subscription s ON s.id = i.subscription_id
             WHERE i.id = NEW.first_invoice_id AND i.office_id = NEW.office_id
               AND s.id = NEW.subscription_id AND s.office_id = NEW.office_id
               AND i.invoice_kind = 'SUBSCRIPTION' AND i.status = 'PAID' AND i.paid_at IS NOT NULL
               AND i.amount = contract.promotion_first_amount_won
               AND i.billing_period_start = NEW.paid_period_starts_at
               AND i.billing_period_end = NEW.paid_period_ends_at
               AND EXISTS (
                   SELECT FROM billing_flat_rate_paid_consent pc
                    WHERE pc.contract_id = contract.id AND pc.purchase_consent_id = i.purchase_consent_id))
       OR EXISTS (
            SELECT FROM billing_invoice other
             WHERE other.invoice_kind = 'SUBSCRIPTION' AND other.office_id = NEW.office_id
               AND other.paid_at IS NOT NULL AND other.id <> NEW.first_invoice_id) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'launch paid promotion benefit does not match its first payment';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_launch_paid_promotion_benefit
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_paid_promotion_benefit
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_paid_promotion_benefit();

-- 혜택이 기록된 사무소의 무료 기간과 겹치는 구독 청구서는 만들거나 옮길 수 없다. 무료 기간 끝부터 시작하는 정상 갱신 청구는 허용한다.
CREATE FUNCTION billing_block_launch_paid_promotion_free_period_invoice() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.invoice_kind = 'SUBSCRIPTION' AND EXISTS (
        SELECT FROM billing_launch_paid_promotion_benefit b
         WHERE b.office_id = NEW.office_id AND b.first_invoice_id <> NEW.id
           AND NEW.billing_period_start < b.free_period_ends_at
           AND NEW.billing_period_end > b.paid_period_ends_at) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'launch paid promotion free period cannot be invoiced';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_block_launch_paid_promotion_free_period_invoice
BEFORE INSERT OR UPDATE OF invoice_kind, office_id, billing_period_start, billing_period_end
ON billing_invoice
FOR EACH ROW EXECUTE FUNCTION billing_block_launch_paid_promotion_free_period_invoice();

-- 철회는 첫 할인 결제가 승인되지 않았고 진행 중인 결제도 없을 때만 남길 수 있다. 대표 본인 또는 운영자 결정만 허용한다.
CREATE FUNCTION billing_guard_launch_paid_promotion_withdrawal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch paid promotion withdrawal is durable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    NEW.withdrawn_at := clock_timestamp();
    IF NOT EXISTS (
        SELECT FROM billing_flat_rate_contract c
         WHERE c.id = NEW.contract_id AND c.office_id = NEW.office_id
           AND c.kind = 'LAUNCH_PAID_PROMOTION')
       OR EXISTS (SELECT FROM billing_launch_paid_promotion_benefit b WHERE b.contract_id = NEW.contract_id)
       OR EXISTS (
            SELECT FROM billing_invoice i
              LEFT JOIN subscription s ON s.id = i.subscription_id
             WHERE i.invoice_kind = 'SUBSCRIPTION'
               AND (i.office_id = NEW.office_id OR s.office_id = NEW.office_id)
               AND (i.paid_at IS NOT NULL OR i.status IN ('PROCESSING', 'VERIFYING')))
       OR (NEW.reason = 'OWNER_REQUEST' AND NEW.withdrawn_by_user_id IS DISTINCT FROM (
            SELECT m.user_id FROM office_membership m
             WHERE m.id = NEW.withdrawn_by_membership_id AND m.office_id = NEW.office_id
               AND m.role = 'OWNER' AND m.status = 'APPROVED')) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'launch paid promotion withdrawal requires an unpaid contract';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_launch_paid_promotion_withdrawal
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_paid_promotion_withdrawal
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_paid_promotion_withdrawal();

-- 카드 승인 뒤 혜택 기록이 실패해 결제 반영이 되돌아간 기록이다. 반영 트랜잭션과 따로 남겨 운영 경보와 재처리 확인에 쓴다.
CREATE TABLE billing_launch_paid_promotion_benefit_failure (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    invoice_id bigint NOT NULL REFERENCES billing_invoice(id),
    office_id bigint NOT NULL REFERENCES office(id),
    failure_code varchar(80) NOT NULL CHECK (length(btrim(failure_code)) BETWEEN 1 AND 80),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX ix_launch_paid_benefit_failure_invoice
    ON billing_launch_paid_promotion_benefit_failure (invoice_id);

CREATE FUNCTION billing_guard_launch_paid_promotion_benefit_failure() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'benefit failure record is durable';
    END IF;
    NEW.recorded_at := clock_timestamp();
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_launch_paid_promotion_benefit_failure
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_paid_promotion_benefit_failure
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_paid_promotion_benefit_failure();

-- 계약의 첫 할인 결제 기한이다. 계약 때 고정한 기한을 기준으로 하고, 지금 정책 개정이 기한을 늘렸거나 없앴으면 그쪽을 따른다.
-- 정책 개정으로 이미 확정한 계약의 기한을 줄일 수는 없다. NULL은 기한 없음이다.
CREATE FUNCTION billing_launch_paid_promotion_first_payment_deadline(target_contract uuid)
RETURNS timestamptz LANGUAGE sql STABLE AS $$
    SELECT CASE
               WHEN c.promotion_first_payment_deadline_at IS NULL THEN NULL
               WHEN current.id IS NOT NULL AND current.first_payment_deadline_at IS NULL THEN NULL
               ELSE greatest(c.promotion_first_payment_deadline_at, current.first_payment_deadline_at)
           END
      FROM billing_flat_rate_contract c
      JOIN billing_launch_paid_promotion_policy_revision contracted
        ON contracted.id = c.promotion_policy_revision_id
      LEFT JOIN billing_launch_paid_promotion_policy_revision current
        ON current.id = billing_launch_paid_promotion_effective_revision(
               contracted.program_code, clock_timestamp())
     WHERE c.id = target_contract AND c.kind = 'LAUNCH_PAID_PROMOTION';
$$;

-- 첫 할인 결제 전이면 계약의 첫 결제 기한 안인지, 첫 결제 뒤면 갱신 청구를 막는 다른 혜택이 생기지 않았는지 본다.
-- 정책 일시 중지·종료는 이미 확정한 계약의 결제를 막지 않는다. 철회한 계약은 닫혀 있다.
CREATE FUNCTION billing_launch_paid_promotion_open(target_office bigint)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM billing_flat_rate_contract c
          JOIN office o ON o.id = c.office_id
         WHERE c.office_id = target_office AND c.kind = 'LAUNCH_PAID_PROMOTION'
           AND o.closed_at IS NULL
           AND NOT billing_launch_paid_promotion_withdrawn(c.id)
           AND NOT EXISTS (SELECT FROM billing_launch_trial_entitlement WHERE office_id = c.office_id)
           AND NOT EXISTS (SELECT FROM promotion_grant WHERE office_id = c.office_id)
           AND NOT EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = c.office_id)
           AND NOT EXISTS (SELECT FROM billing_start_customer_agreement WHERE office_id = c.office_id)
           AND (EXISTS (SELECT FROM billing_launch_paid_promotion_benefit b WHERE b.contract_id = c.id)
                OR billing_launch_paid_promotion_first_payment_deadline(c.id) IS NULL
                OR billing_launch_paid_promotion_first_payment_deadline(c.id) > clock_timestamp()));
$$;

-- 프로모션 계약 사무소에는 다른 무료 혜택을 새로 붙이지 않는다.
CREATE FUNCTION billing_block_free_benefit_after_launch_paid_promotion() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT FROM billing_flat_rate_contract c
         WHERE c.office_id = NEW.office_id AND c.kind = 'LAUNCH_PAID_PROMOTION'
           AND NOT billing_launch_paid_promotion_withdrawn(c.id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'office already holds the launch paid promotion';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_block_entitlement_after_launch_paid_promotion
BEFORE INSERT ON billing_launch_trial_entitlement
FOR EACH ROW EXECUTE FUNCTION billing_block_free_benefit_after_launch_paid_promotion();

CREATE TRIGGER billing_block_grant_after_launch_paid_promotion
BEFORE INSERT ON promotion_grant
FOR EACH ROW EXECUTE FUNCTION billing_block_free_benefit_after_launch_paid_promotion();

-- 9. 기존 정액 계약·동의·청구 가드에 새 유형을 더한다. 기존 두 유형의 조건은 V60 그대로다.
CREATE OR REPLACE FUNCTION billing_guard_flat_rate_contract() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'flat rate contract is immutable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    IF EXISTS (
        SELECT FROM billing_invoice i
          LEFT JOIN subscription s ON s.id = i.subscription_id
         WHERE i.invoice_kind = 'SUBSCRIPTION'
           AND (i.office_id = NEW.office_id OR s.office_id = NEW.office_id)
    ) OR NEW.occupied_seats <> billing_count_office_seats(NEW.office_id)
      OR NOT billing_flat_rate_quote_snapshot_matches(NEW) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'flat rate contract does not match its approved records';
    END IF;
    IF NEW.kind <> 'LAUNCH_PAID_PROMOTION' AND EXISTS (
        SELECT FROM billing_flat_rate_contract c
         WHERE c.office_id = NEW.office_id AND c.kind = 'LAUNCH_PAID_PROMOTION'
           AND NOT billing_launch_paid_promotion_withdrawn(c.id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'office already holds the launch paid promotion';
    END IF;
    IF NEW.kind = 'LAUNCH_TRIAL_CONTINUATION' AND NOT EXISTS (
        SELECT FROM billing_launch_trial_entitlement e
          JOIN billing_office_seat_term st ON st.office_id = e.office_id AND st.revision = e.seat_revision
          JOIN promotion_grant g ON g.id = e.grant_id AND g.office_id = e.office_id
          JOIN subscription s ON s.id = e.subscription_id AND s.office_id = e.office_id
         WHERE e.office_id = NEW.office_id AND e.seat_revision = NEW.seat_revision
           AND st.expires_at IS NULL AND st.plan_code = NEW.plan_code
           AND st.member_limit = NEW.member_limit
           AND (e.quote_id <> NEW.quote_id OR (
                st.monthly_amount_won = NEW.monthly_amount_won
                AND (st.terms_code, st.terms_version, st.terms_content_hash)
                    = (NEW.terms_code, NEW.terms_version, NEW.terms_content_hash)))
           AND g.free_ends_at = NEW.first_charge_eligible_at AND s.trial_ends_at = g.free_ends_at
           AND ((g.status = 'ACTIVE' AND NEW.confirmed_at < g.free_ends_at AND s.status = 'TRIAL')
             OR (g.status = 'CONVERSION_PENDING' AND NEW.confirmed_at >= g.free_ends_at
                 AND s.status = 'PRE_PAYMENT' AND s.ended_at IS NULL))
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'flat rate contract does not match its approved records';
    END IF;
    IF NEW.kind = 'GENERAL_FIRST_PAID' AND (
        NOT EXISTS (
            SELECT FROM billing_launch_promotion_enrollment e
              JOIN subscription s ON s.office_id = e.office_id
             WHERE e.office_id = NEW.office_id AND e.policy_version = 'DEC_2026_V1'
               AND e.status = 'INELIGIBLE' AND e.offer = 'NONE'
               AND s.status = 'PRE_PAYMENT' AND s.promotion_campaign_id IS NULL
               AND s.current_period_start IS NULL AND s.cycle_anchor_at IS NULL AND s.ended_at IS NULL
               AND (s.trial_ends_at IS NULL OR s.trial_ends_at <= NEW.confirmed_at)
        )
        OR EXISTS (SELECT FROM billing_launch_trial_entitlement WHERE office_id = NEW.office_id)
        OR EXISTS (SELECT FROM promotion_grant WHERE office_id = NEW.office_id)
        OR EXISTS (SELECT FROM billing_start_customer_agreement WHERE office_id = NEW.office_id)
        OR EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = NEW.office_id)
        OR EXISTS (
            SELECT FROM subscription_purchase_consent pc JOIN subscription s ON s.id = pc.subscription_id
             WHERE s.office_id = NEW.office_id)
        OR NOT billing_general_first_paid_open(NEW.office_id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'office is not a confirmed general paid candidate';
    END IF;
    IF NEW.kind = 'LAUNCH_PAID_PROMOTION' AND NOT billing_launch_paid_promotion_contract_valid(NEW) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'launch paid promotion contract does not match its approved policy';
    END IF;
    RETURN NEW;
END;
$$;

-- 철회한 출시 유료 프로모션 계약은 사무소의 결제 시작 시각 판단에서 뺀다. 나머지는 V60 그대로다.
CREATE OR REPLACE FUNCTION billing_flat_rate_contract_charge_not_before(target_office bigint)
RETURNS timestamptz LANGUAGE sql STABLE AS $$
    SELECT CASE WHEN c.kind = 'LAUNCH_TRIAL_CONTINUATION'
                THEN greatest(c.first_charge_eligible_at, g.free_ends_at, s.trial_ends_at,
                              s.first_billing_scheduled_at)
                ELSE c.confirmed_at END
      FROM billing_flat_rate_contract c
      LEFT JOIN billing_launch_trial_entitlement e
        ON c.kind = 'LAUNCH_TRIAL_CONTINUATION' AND e.office_id = c.office_id
      LEFT JOIN promotion_grant g ON g.id = e.grant_id
      LEFT JOIN subscription s ON s.id = e.subscription_id
     WHERE c.office_id = target_office AND NOT billing_launch_paid_promotion_withdrawn(c.id)
     ORDER BY (c.kind = 'LAUNCH_TRIAL_CONTINUATION') DESC, c.id
     LIMIT 1;
$$;

CREATE OR REPLACE FUNCTION billing_validate_office_seats(target_office bigint, occupied bigint) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE
    term billing_office_seat_term%ROWTYPE;
    contract_limit integer;
BEGIN
    SELECT * INTO term FROM billing_office_seat_term
     WHERE office_id = target_office ORDER BY revision DESC LIMIT 1;
    IF FOUND THEN
        IF occupied > term.member_limit OR term.expires_at <= clock_timestamp() THEN
            RAISE EXCEPTION USING ERRCODE = '23P50', MESSAGE = 'office seat capacity exceeded';
        END IF;
        RETURN;
    END IF;
    SELECT member_limit INTO contract_limit FROM billing_flat_rate_contract
     WHERE office_id = target_office AND kind IN ('GENERAL_FIRST_PAID', 'LAUNCH_PAID_PROMOTION')
       AND NOT billing_launch_paid_promotion_withdrawn(id)
     ORDER BY member_limit LIMIT 1;
    IF FOUND AND occupied > contract_limit THEN
        RAISE EXCEPTION USING ERRCODE = '23P50', MESSAGE = 'office seat capacity exceeded';
    END IF;
END;
$$;

DO $$
DECLARE
    target record;
    dropped integer := 0;
BEGIN
    FOR target IN
        SELECT conname FROM pg_constraint
         WHERE conrelid = 'billing_flat_rate_paid_consent'::regclass AND contype = 'c'
           AND pg_get_constraintdef(oid) LIKE '%FLAT_RATE_PAID_RECONSENT_V1%'
    LOOP
        EXECUTE format('ALTER TABLE billing_flat_rate_paid_consent DROP CONSTRAINT %I', target.conname);
        dropped := dropped + 1;
    END LOOP;
    IF dropped <> 1 THEN
        RAISE EXCEPTION 'expected the V57 paid consent statement check, found %', dropped;
    END IF;
END;
$$;

ALTER TABLE billing_flat_rate_paid_consent
    ADD CONSTRAINT ck_billing_flat_rate_paid_consent_statement_version
        CHECK (statement_version IN ('FLAT_RATE_PAID_CONVERSION_V1', 'FLAT_RATE_PAID_RECONSENT_V1',
                                     'LAUNCH_PAID_PROMOTION_CONSENT_V1'));

CREATE OR REPLACE FUNCTION billing_guard_flat_rate_paid_consent() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    contract billing_flat_rate_contract%ROWTYPE;
    not_before timestamptz;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'flat rate paid consent is immutable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    SELECT * INTO contract FROM billing_flat_rate_contract WHERE id = NEW.contract_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'flat rate paid consent does not match its approved records';
    END IF;
    not_before := billing_flat_rate_contract_charge_not_before(NEW.office_id);
    IF contract.office_id IS DISTINCT FROM NEW.office_id
       OR not_before IS NULL OR NEW.charge_not_before IS DISTINCT FROM not_before
       OR NEW.recorded_at < not_before
       OR NEW.consented_by_user_id IS DISTINCT FROM (
            SELECT m.user_id FROM office_membership m
             WHERE m.id = NEW.consented_by_membership_id AND m.office_id = NEW.office_id
               AND m.role = 'OWNER' AND m.status = 'APPROVED')
       OR (contract.kind <> 'LAUNCH_PAID_PROMOTION'
           AND NEW.statement_version = 'LAUNCH_PAID_PROMOTION_CONSENT_V1')
       OR (contract.kind = 'LAUNCH_PAID_PROMOTION'
           AND NEW.statement_version NOT IN ('LAUNCH_PAID_PROMOTION_CONSENT_V1', 'FLAT_RATE_PAID_RECONSENT_V1'))
       OR (contract.kind = 'LAUNCH_TRIAL_CONTINUATION' AND NOT EXISTS (
            SELECT FROM subscription s
              JOIN billing_launch_trial_entitlement e ON e.subscription_id = s.id
              JOIN promotion_grant g ON g.id = e.grant_id
             WHERE s.id = NEW.subscription_id AND s.office_id = NEW.office_id
               AND e.office_id = NEW.office_id
               AND s.status IN ('PRE_PAYMENT', 'ACTIVE', 'PAST_DUE_GRACE', 'PAST_DUE_RESTRICTED')
               AND g.status = 'CONVERSION_PENDING'))
       OR (contract.kind = 'GENERAL_FIRST_PAID' AND (
            NOT EXISTS (
                SELECT FROM subscription s
                 WHERE s.id = NEW.subscription_id AND s.office_id = NEW.office_id
                   AND s.status IN ('PRE_PAYMENT', 'ACTIVE', 'PAST_DUE_GRACE', 'PAST_DUE_RESTRICTED'))
            OR NOT billing_general_first_paid_open(NEW.office_id)))
       OR (contract.kind = 'LAUNCH_PAID_PROMOTION' AND (
            NOT EXISTS (
                SELECT FROM subscription s
                 WHERE s.id = NEW.subscription_id AND s.office_id = NEW.office_id
                   AND s.status IN ('PRE_PAYMENT', 'ACTIVE', 'PAST_DUE_GRACE', 'PAST_DUE_RESTRICTED'))
            OR NOT billing_launch_paid_promotion_open(NEW.office_id)))
       OR NOT EXISTS (
            SELECT FROM subscription_purchase_consent pc
              JOIN terms_agreement ta ON ta.id = pc.terms_agreement_id
              JOIN terms_catalog agreed
                ON (agreed.terms_code, agreed.terms_version) = (ta.terms_code, ta.terms_version)
              JOIN terms_catalog bound
                ON (bound.terms_code, bound.terms_version) = (contract.terms_code, contract.terms_version)
             WHERE pc.id = NEW.purchase_consent_id AND pc.subscription_id = NEW.subscription_id
               AND pc.terms_agreement_id = NEW.terms_agreement_id AND pc.agreed
               AND pc.user_id = NEW.consented_by_user_id
               AND ta.terms_code = contract.terms_code AND ta.agreed
               AND (ta.terms_version = contract.terms_version
                    OR (agreed.effective_at > bound.effective_at
                        AND agreed.effective_at <= NEW.recorded_at))
               AND pc.total_amount_incl_vat = contract.monthly_amount_won
               AND pc.vat_amount = contract.vat_amount_won
               AND pc.amount_limit = contract.monthly_amount_won
               AND pc.recorded_at = NEW.recorded_at)
       OR NOT EXISTS (
            SELECT FROM billing_customer bc
             WHERE bc.office_id = NEW.office_id AND bc.billing_key_encrypted IS NOT NULL
               AND bc.billing_key_pg_environment = NEW.billing_key_environment) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'flat rate paid consent does not match its approved records';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION billing_block_legacy_purchase_for_flat_rate_contract()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target_office bigint;
    contract billing_flat_rate_contract%ROWTYPE;
    benefit billing_launch_paid_promotion_benefit%ROWTYPE;
    not_before timestamptz;
    allowed boolean := false;
BEGIN
    IF TG_TABLE_NAME = 'billing_invoice' THEN
        IF NEW.invoice_kind <> 'SUBSCRIPTION' THEN
            RETURN NEW;
        END IF;
    END IF;
    SELECT s.office_id INTO target_office FROM subscription s WHERE s.id = NEW.subscription_id;
    IF target_office IS NULL THEN
        RETURN NEW;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || target_office, 0));
    SELECT * INTO contract FROM billing_flat_rate_contract c
     WHERE c.office_id = target_office AND NOT billing_launch_paid_promotion_withdrawn(c.id)
     ORDER BY (c.kind = 'LAUNCH_TRIAL_CONTINUATION') DESC, c.id LIMIT 1;
    IF NOT FOUND THEN
        RETURN NEW;
    END IF;
    IF TG_TABLE_NAME = 'subscription_purchase_consent' THEN
        IF NOT COALESCE(NEW.agreed, false) THEN
            RETURN NEW;
        END IF;
    END IF;
    not_before := billing_flat_rate_contract_charge_not_before(target_office);
    IF not_before IS NOT NULL AND contract.kind = 'LAUNCH_PAID_PROMOTION' THEN
        IF TG_TABLE_NAME = 'billing_invoice' THEN
            SELECT * INTO benefit FROM billing_launch_paid_promotion_benefit b
             WHERE b.contract_id = contract.id;
            allowed := COALESCE(
                NEW.office_id = target_office
                AND NEW.consent_amount_limit = contract.monthly_amount_won
                AND NEW.billing_period_start >= not_before
                AND NEW.consented_at >= not_before
                AND EXISTS (
                    SELECT FROM billing_flat_rate_paid_consent pc
                      JOIN billing_customer bc ON bc.office_id = pc.office_id
                     WHERE pc.contract_id = contract.id
                       AND pc.purchase_consent_id = NEW.purchase_consent_id
                       AND pc.recorded_at = NEW.consented_at
                       AND bc.billing_key_encrypted IS NOT NULL
                       AND bc.billing_key_pg_environment = pc.billing_key_environment)
                AND NOT EXISTS (
                    SELECT FROM subscription_purchase_consent later
                     WHERE later.subscription_id = NEW.subscription_id
                       AND later.id > NEW.purchase_consent_id)
                AND billing_launch_paid_promotion_open(target_office)
                AND CASE WHEN benefit.contract_id IS NULL THEN
                         NEW.amount = contract.promotion_first_amount_won
                         AND NEW.vat_included_amount = contract.promotion_first_amount_won
                         AND NEW.billing_period_end = ((NEW.billing_period_start AT TIME ZONE 'Asia/Seoul')
                                                       + interval '1 month') AT TIME ZONE 'Asia/Seoul'
                         AND NOT EXISTS (
                             SELECT FROM billing_invoice paid
                              WHERE paid.invoice_kind = 'SUBSCRIPTION' AND paid.office_id = target_office
                                AND paid.paid_at IS NOT NULL)
                    ELSE NEW.amount = contract.monthly_amount_won
                         AND NEW.vat_included_amount = contract.monthly_amount_won
                         AND NEW.billing_period_start >= benefit.free_period_ends_at
                    END, false);
        ELSE
            allowed := COALESCE(
                NEW.total_amount_incl_vat = contract.monthly_amount_won
                AND NEW.vat_amount = contract.vat_amount_won
                AND NEW.amount_limit = contract.monthly_amount_won
                AND NEW.recorded_at >= not_before
                AND billing_launch_paid_promotion_open(target_office)
                AND EXISTS (
                    SELECT FROM subscription s
                     WHERE s.id = NEW.subscription_id
                       AND s.status IN ('PRE_PAYMENT', 'ACTIVE', 'PAST_DUE_GRACE',
                                        'PAST_DUE_RESTRICTED')), false);
        END IF;
    ELSIF not_before IS NOT NULL AND (contract.kind = 'LAUNCH_TRIAL_CONTINUATION'
        OR (contract.kind = 'GENERAL_FIRST_PAID' AND billing_general_first_paid_open(target_office))) THEN
        IF TG_TABLE_NAME = 'billing_invoice' THEN
            allowed := COALESCE(
                NEW.office_id = target_office
                AND NEW.amount = contract.monthly_amount_won
                AND NEW.vat_included_amount = contract.monthly_amount_won
                AND NEW.consent_amount_limit = contract.monthly_amount_won
                AND NEW.billing_period_start >= not_before
                AND NEW.consented_at >= not_before
                AND EXISTS (
                    SELECT FROM billing_flat_rate_paid_consent pc
                      JOIN billing_customer bc ON bc.office_id = pc.office_id
                     WHERE pc.contract_id = contract.id
                       AND pc.purchase_consent_id = NEW.purchase_consent_id
                       AND pc.recorded_at = NEW.consented_at
                       AND bc.billing_key_encrypted IS NOT NULL
                       AND bc.billing_key_pg_environment = pc.billing_key_environment)
                AND NOT EXISTS (
                    SELECT FROM subscription_purchase_consent later
                     WHERE later.subscription_id = NEW.subscription_id
                       AND later.id > NEW.purchase_consent_id), false);
        ELSE
            allowed := COALESCE(
                NEW.total_amount_incl_vat = contract.monthly_amount_won
                AND NEW.vat_amount = contract.vat_amount_won
                AND NEW.amount_limit = contract.monthly_amount_won
                AND NEW.recorded_at >= not_before
                AND EXISTS (
                    SELECT FROM subscription s
                     WHERE s.id = NEW.subscription_id
                       AND s.status IN ('PRE_PAYMENT', 'ACTIVE', 'PAST_DUE_GRACE',
                                        'PAST_DUE_RESTRICTED')), false);
        END IF;
    END IF;
    IF NOT allowed THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = 'flat rate contract requires a separately approved paid route';
    END IF;
    RETURN NEW;
END;
$$;

COMMENT ON TABLE billing_promotion_issuance_revision IS '무료 혜택 프로그램의 신규 발급 일시 중지·재개 개정이다. 지금은 특별 혜택(SPECIAL_FREE) 신규 대상 제안만 다룬다. 중지는 새 대상 제안만 막고, 이미 제안·승인된 대상과 기록된 혜택은 바꾸지 않는다. 마이그레이션 시드 행은 대표 지시 근거로 운영자 승인 없이 기록했으며 승인자 칸은 비어 있다.';
COMMENT ON TABLE billing_launch_paid_promotion_policy_revision IS '출시 유료 프로모션 정책 개정이다. 신청 기간, 첫 결제 할인율, 첫 유료 기간 뒤 무료 개월, 대상 요금제, 정원, 첫 결제 기한, 특별 대상 제외, 공개 여부와 공개·내부 문구를 담는다. 개정은 지우거나 고칠 수 없고 새 개정을 제안·승인해 바꾼다. 이미 확정한 계약은 확정 때의 개정 조건을 그대로 쓴다.';
COMMENT ON COLUMN billing_launch_paid_promotion_policy_revision.application_ends_at IS '신청 마감 시각(이 시각 미만까지 신청 가능)이다. 2026-12-31 23:59:59 KST까지 받으려면 2027-01-01 00:00 KST를 넣는다.';
COMMENT ON COLUMN billing_launch_paid_promotion_policy_revision.first_payment_deadline_at IS '신청한 계약의 첫 할인 결제를 받을 수 있는 마지막 시각이다. 비어 있으면 기한이 없다. 결제 개방이 늦어지면 운영자가 새 개정으로 늘린다.';
COMMENT ON COLUMN billing_launch_paid_promotion_policy_revision.capacity IS '프로그램 전체에서 확정할 수 있는 계약 수 상한이다. 개정마다 따로 세지 않는다.';
COMMENT ON COLUMN billing_launch_paid_promotion_policy_revision.internal_description IS '운영자만 보는 내부 설명이다. 고객 응답에는 나가지 않는다.';
COMMENT ON COLUMN billing_flat_rate_contract.promotion_first_amount_won IS '출시 유료 프로모션 계약의 첫 결제 금액(부가세 포함)이다. 정상 월 이용료에 (100 - 할인율)을 곱해 100으로 나눈 몫이다.';
COMMENT ON COLUMN billing_flat_rate_contract.promotion_free_months IS '출시 유료 프로모션 계약에서 첫 유료 1개월이 끝난 뒤 청구하지 않는 개월 수의 스냅샷이다.';
COMMENT ON TABLE billing_launch_paid_promotion_claim IS '출시 유료 프로모션을 받은 등록 신원(등록 기관·중개사무소 등록번호) 기록이다. 계약 확정 트리거가 같은 트랜잭션에서 쓰며 같은 신원은 다시 받을 수 없다. 첫 결제 전에 철회한 신청은 정원과 신원 1회 판정에서 빠진다.';
COMMENT ON TABLE billing_launch_paid_promotion_withdrawal IS '출시 유료 프로모션 계약의 첫 결제 전 철회 기록이다. 대표 요청 또는 운영자 결정(사유 필수)만 허용하며 지우거나 고칠 수 없다. 철회한 계약은 결제·동의·정원에서 빠지고 사무소는 기존 결제 경로로 돌아간다. 같은 사무소는 계약 유형별 1건 제약 때문에 다시 신청할 수 없다.';
COMMENT ON FUNCTION billing_block_launch_paid_promotion_free_period_invoice() IS '출시 유료 프로모션 혜택이 기록된 사무소에 무료 기간과 겹치는 구독 청구서를 만들지 못하게 막는다. 무료 기간 끝부터 시작하는 정상 갱신 청구는 허용한다.';
COMMENT ON TABLE billing_launch_paid_promotion_benefit_failure IS '카드 승인 뒤 혜택 기록이 실패해 결제 반영이 되돌아간 기록이다. 결제 시도는 확인 중으로 남아 결제 결과 확인 작업이 다시 반영하고, 대사 경보가 혜택 미기록 상태를 알린다.';
COMMENT ON COLUMN billing_flat_rate_contract.promotion_first_payment_deadline_at IS '계약 확정 때 정책의 첫 할인 결제 기한 스냅샷이다. 비어 있으면 기한이 없다. 이후 정책 개정은 이 기한을 늘릴 수만 있다.';
COMMENT ON FUNCTION billing_launch_paid_promotion_first_payment_deadline(uuid) IS '계약의 실제 첫 할인 결제 기한이다. 계약 스냅샷과 지금 정책 개정 중 늦은 쪽이며, 둘 중 하나라도 기한이 없으면 기한이 없다.';
COMMENT ON TABLE billing_launch_paid_promotion_benefit IS '첫 할인 결제 성공과 같은 트랜잭션에서 기록하는 혜택 일정이다. 유료 기간은 첫 결제 시각부터 한 달(KST 달력), 무료 기간 끝은 첫 결제 시각부터 1+무료 개월(KST 달력, 말일 보정)이며 그 시각부터 정상 요금 갱신 청구를 한다. 할인액과 무료 개월의 정상가 합계를 따로 남겨 매출·할인·무료 혜택을 구분해 집계한다.';
COMMENT ON FUNCTION billing_launch_paid_promotion_open(bigint) IS '출시 유료 프로모션 계약 사무소가 자동 갱신 동의와 청구를 할 수 있는지 본다. 첫 결제 전이면 계약의 첫 결제 기한(줄일 수 없고 늘릴 수 있음), 첫 결제 뒤면 다른 혜택이 붙지 않았는지만 본다. 정책 중지·종료는 확정 계약을 막지 않는다. 철회한 계약은 닫혀 있다.';
