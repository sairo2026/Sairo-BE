-- 1. 출시 유료 프로모션 첫 결제 청구서가 전액 환불되어 구독과 혜택을 끝낸 기록이다.
-- 계약·혜택 행은 불변이므로 지우거나 고치지 않고 이 기록으로 효력을 끝낸다. 한 계약과 한 환불은 한 번만 남긴다.
CREATE TABLE billing_launch_paid_promotion_refund_closure (
    contract_id uuid PRIMARY KEY REFERENCES billing_flat_rate_contract(id),
    office_id bigint NOT NULL UNIQUE REFERENCES office(id),
    subscription_id bigint NOT NULL REFERENCES subscription(id),
    first_invoice_id bigint NOT NULL UNIQUE REFERENCES billing_invoice(id),
    refund_request_id bigint NOT NULL UNIQUE REFERENCES refund_request(id),
    reason_code varchar(40) NOT NULL CHECK (reason_code = 'REFUND_FULL_FIRST_PAYMENT'),
    basis varchar(30) NOT NULL CHECK (basis IN ('OWNER_REFUND_REQUEST', 'INTERNAL_TEST_OFFICE')),
    closed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE FUNCTION billing_guard_launch_paid_promotion_refund_closure() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'refund closure is durable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    NEW.closed_at := clock_timestamp();
    IF NOT EXISTS (
        SELECT FROM billing_launch_paid_promotion_benefit b
          JOIN billing_invoice i ON i.id = b.first_invoice_id
          JOIN refund_request r ON r.invoice_id = i.id
         WHERE b.contract_id = NEW.contract_id AND b.office_id = NEW.office_id
           AND b.subscription_id = NEW.subscription_id AND b.first_invoice_id = NEW.first_invoice_id
           AND i.status = 'FULLY_REFUNDED'
           AND r.id = NEW.refund_request_id AND r.status = 'COMPLETED') THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'refund closure requires a fully refunded first payment';
    END IF;
    IF NOT EXISTS (
        SELECT FROM refund_request r
         WHERE r.id = NEW.refund_request_id AND r.pg_refund_id IS NOT NULL
           AND r.pg_refund_id NOT LIKE 'MANUAL:%') THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'refund closure requires a refund confirmed by the payment gateway';
    END IF;
    IF NEW.basis = 'OWNER_REFUND_REQUEST' AND NOT EXISTS (
        SELECT FROM refund_request r JOIN billing_invoice i ON i.id = r.invoice_id
         WHERE r.id = NEW.refund_request_id
           AND r.reason_code IN ('WITHDRAWAL_REQUEST', 'LEGAL_WITHDRAWAL', 'FIRST_PAYMENT_FULL_REFUND')
           AND r.refund_amount = i.amount
           AND NOT EXISTS (
               SELECT FROM refund_request o
                WHERE o.invoice_id = r.invoice_id AND o.status = 'COMPLETED' AND o.id <> r.id)) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'refund closure by owner request requires a single full withdrawal refund';
    END IF;
    IF NEW.basis = 'INTERNAL_TEST_OFFICE' AND NOT billing_internal_test_office(NEW.office_id) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'refund closure by internal test basis requires a classified internal test office';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_launch_paid_promotion_refund_closure
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_paid_promotion_refund_closure
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_paid_promotion_refund_closure();

CREATE FUNCTION billing_launch_paid_promotion_refund_closed(target_contract uuid)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM billing_launch_paid_promotion_refund_closure x WHERE x.contract_id = target_contract);
$$;

-- 전액 환불로 끝난 계약은 더 이상 열려 있지 않다. 청구서 생성 트리거와 청구 가능 판정이 이 함수를 쓴다.
CREATE OR REPLACE FUNCTION billing_launch_paid_promotion_open(target_office bigint)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM billing_flat_rate_contract c
          JOIN office o ON o.id = c.office_id
         WHERE c.office_id = target_office AND c.kind = 'LAUNCH_PAID_PROMOTION'
           AND o.closed_at IS NULL
           AND NOT billing_launch_paid_promotion_withdrawn(c.id)
           AND NOT billing_launch_paid_promotion_refund_closed(c.id)
           AND NOT EXISTS (SELECT FROM billing_launch_trial_entitlement WHERE office_id = c.office_id)
           AND NOT EXISTS (SELECT FROM promotion_grant WHERE office_id = c.office_id)
           AND NOT EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = c.office_id)
           AND NOT EXISTS (SELECT FROM billing_start_customer_agreement WHERE office_id = c.office_id)
           AND (EXISTS (SELECT FROM billing_launch_paid_promotion_benefit b WHERE b.contract_id = c.id)
                OR billing_launch_paid_promotion_first_payment_deadline(c.id) IS NULL
                OR billing_launch_paid_promotion_first_payment_deadline(c.id) > clock_timestamp()));
$$;

COMMENT ON TABLE billing_launch_paid_promotion_refund_closure IS '출시 유료 프로모션 첫 결제 청구서가 PG 확정 전액 환불로 끝나 구독과 무료 혜택을 닫은 기록이다. 계약·혜택 행은 불변이라 이 기록으로 효력을 끝내며, 지우거나 고칠 수 없다';

-- 2. 환불 신청 분류를 늘린다. 이용 취소·청약철회 요청과 기타는 신청 분류일 뿐 금액 산정과 승인 규칙은 서비스 장애와 같다.
DO $$
DECLARE
    target record;
    dropped integer := 0;
BEGIN
    FOR target IN
        SELECT conname FROM pg_constraint
         WHERE conrelid = 'refund_request'::regclass AND contype = 'c'
           AND (pg_get_constraintdef(oid) LIKE '%reason_code%'
                OR pg_get_constraintdef(oid) LIKE '%reason_event_type%')
    LOOP
        EXECUTE format('ALTER TABLE refund_request DROP CONSTRAINT %I', target.conname);
        dropped := dropped + 1;
    END LOOP;
    IF dropped <> 2 THEN
        RAISE EXCEPTION 'expected the reason code and reason event type checks, found %', dropped;
    END IF;
END;
$$;

ALTER TABLE refund_request
    ADD CONSTRAINT ck_refund_request_reason_code CHECK (reason_code IN (
        'CANCELLATION', 'AUTH_SUSPENSION', 'DUPLICATE_CHARGE', 'INCORRECT_CHARGE',
        'SERVICE_FAILURE', 'LATE_APPROVAL', 'POLICY_COMPENSATION', 'WITHDRAWAL_REQUEST',
        'LEGAL_WITHDRAWAL', 'FIRST_PAYMENT_FULL_REFUND', 'OTHER')),
    ADD CONSTRAINT ck_refund_request_reason_event_type CHECK (reason_event_type IN (
        'INVOICE', 'SUBSCRIPTION_CANCELLATION', 'AUTH_SUSPENSION', 'SERVICE_INCIDENT',
        'LATE_APPROVAL', 'POLICY_COMPENSATION', 'USER_REQUEST'));

-- 3. 내부 시험 사무소 분류. 실청구 허용 목록과 별개이며, 분류와 해제는 운영자가 사유와 함께 이력으로만 남긴다.
CREATE TABLE billing_internal_test_office_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id),
    action varchar(10) NOT NULL CHECK (action IN ('CLASSIFY', 'RELEASE')),
    operator_id bigint NOT NULL REFERENCES operator_account(id),
    reason varchar(500) NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 500),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX ix_internal_test_office_event_office ON billing_internal_test_office_event (office_id, id DESC);

CREATE FUNCTION billing_internal_test_office(target_office bigint) RETURNS boolean
LANGUAGE sql STABLE AS $$
    SELECT COALESCE((
        SELECT e.action = 'CLASSIFY'
          FROM billing_internal_test_office_event e
         WHERE e.office_id = target_office
         ORDER BY e.id DESC LIMIT 1), false);
$$;

CREATE FUNCTION billing_guard_internal_test_office_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'internal test office history is durable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:internal-test-office:' || NEW.office_id, 0));
    NEW.recorded_at := clock_timestamp();
    IF NEW.action = 'CLASSIFY' AND billing_internal_test_office(NEW.office_id) THEN
        RAISE EXCEPTION USING ERRCODE = '23505', MESSAGE = 'office is already classified as an internal test office';
    END IF;
    IF NEW.action = 'RELEASE' AND NOT billing_internal_test_office(NEW.office_id) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'office is not classified as an internal test office';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_internal_test_office_event
BEFORE INSERT OR UPDATE OR DELETE ON billing_internal_test_office_event
FOR EACH ROW EXECUTE FUNCTION billing_guard_internal_test_office_event();

-- 4. 거래·환불 단위 주석. 원장과 환불 행은 바꾸지 않고 내부 시험 사무소의 거래에 설명만 덧붙인다.
CREATE TABLE billing_internal_test_annotation (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id),
    target_type varchar(10) NOT NULL CHECK (target_type IN ('INVOICE', 'REFUND')),
    target_id bigint NOT NULL,
    note varchar(500) NOT NULL CHECK (length(btrim(note)) BETWEEN 1 AND 500),
    operator_id bigint NOT NULL REFERENCES operator_account(id),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX ix_internal_test_annotation_target ON billing_internal_test_annotation (target_type, target_id);

CREATE FUNCTION billing_guard_internal_test_annotation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'internal test annotation is durable';
    END IF;
    NEW.recorded_at := clock_timestamp();
    IF NOT billing_internal_test_office(NEW.office_id)
       OR NOT ((NEW.target_type = 'INVOICE' AND EXISTS (
                    SELECT FROM billing_invoice i WHERE i.id = NEW.target_id AND i.office_id = NEW.office_id))
            OR (NEW.target_type = 'REFUND' AND EXISTS (
                    SELECT FROM refund_request r WHERE r.id = NEW.target_id AND r.office_id = NEW.office_id))) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'annotation requires an internal test office and its own invoice or refund';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_internal_test_annotation
BEFORE INSERT OR UPDATE OR DELETE ON billing_internal_test_annotation
FOR EACH ROW EXECUTE FUNCTION billing_guard_internal_test_annotation();

COMMENT ON TABLE billing_internal_test_office_event IS '내부 시험 사무소 분류와 해제 이력이다. 최신 행이 CLASSIFY인 사무소가 내부 시험 사무소이며 실청구 허용 목록과 별개다. 지우거나 고칠 수 없다';
COMMENT ON TABLE billing_internal_test_annotation IS '내부 시험 사무소의 청구서·환불에 덧붙이는 운영자 주석이다. 원장과 환불 행은 바꾸지 않으며 지우거나 고칠 수 없다';

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_member_runtime') THEN
        GRANT SELECT ON billing_launch_paid_promotion_refund_closure TO sairo_member_runtime;
    END IF;
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_operator_runtime') THEN
        GRANT SELECT, INSERT ON billing_launch_paid_promotion_refund_closure TO sairo_operator_runtime;
        GRANT SELECT, INSERT ON billing_internal_test_office_event TO sairo_operator_runtime;
        GRANT SELECT, INSERT ON billing_internal_test_annotation TO sairo_operator_runtime;
        GRANT USAGE ON SEQUENCE billing_internal_test_office_event_id_seq TO sairo_operator_runtime;
        GRANT USAGE ON SEQUENCE billing_internal_test_annotation_id_seq TO sairo_operator_runtime;
    END IF;
END $$;
