ALTER TABLE billing_customer
    ADD COLUMN billing_key_pg_environment VARCHAR(10) NOT NULL DEFAULT 'UNKNOWN',
    ADD COLUMN billing_key_pg_merchant_id VARCHAR(100),
    ADD COLUMN billing_key_pg_credential_ref VARCHAR(100),
    ADD CONSTRAINT ck_billing_customer_pg_environment
        CHECK (billing_key_pg_environment IN ('TEST','LIVE','UNKNOWN')),
    ADD CONSTRAINT ck_billing_customer_pg_provenance CHECK (
        (billing_key_pg_environment = 'UNKNOWN'
            AND billing_key_pg_merchant_id IS NULL AND billing_key_pg_credential_ref IS NULL)
        OR (billing_key_pg_environment = 'TEST' AND billing_key_pg_credential_ref IS NOT NULL)
        OR (billing_key_pg_environment = 'LIVE' AND billing_key_pg_credential_ref IS NOT NULL
            AND billing_key_pg_merchant_id IS NOT NULL)),
    ADD CONSTRAINT ck_billing_customer_pg_provenance_has_key
        CHECK (billing_key_encrypted IS NOT NULL OR billing_key_pg_environment = 'UNKNOWN');

ALTER TABLE billing_pending_key_deletion
    ADD COLUMN pg_environment VARCHAR(10) NOT NULL DEFAULT 'UNKNOWN',
    ADD COLUMN pg_merchant_id VARCHAR(100),
    ADD COLUMN pg_credential_ref VARCHAR(100),
    ADD CONSTRAINT ck_billing_pending_key_deletion_pg_provenance CHECK (
        (pg_environment = 'UNKNOWN' AND pg_merchant_id IS NULL AND pg_credential_ref IS NULL)
        OR (pg_environment = 'TEST' AND pg_credential_ref IS NOT NULL)
        OR (pg_environment = 'LIVE' AND pg_credential_ref IS NOT NULL AND pg_merchant_id IS NOT NULL));

ALTER TABLE billing_charge_attempt
    ADD COLUMN pg_environment VARCHAR(10) NOT NULL DEFAULT 'UNKNOWN',
    ADD COLUMN pg_merchant_id VARCHAR(100),
    ADD COLUMN pg_credential_ref VARCHAR(100),
    ADD CONSTRAINT ck_billing_charge_attempt_pg_provenance CHECK (
        (pg_environment = 'UNKNOWN' AND pg_merchant_id IS NULL AND pg_credential_ref IS NULL)
        OR (pg_environment = 'TEST' AND pg_credential_ref IS NOT NULL)
        OR (pg_environment = 'LIVE' AND pg_credential_ref IS NOT NULL AND pg_merchant_id IS NOT NULL));

ALTER TABLE import_support_request
    ADD COLUMN payment_pg_environment VARCHAR(10) NOT NULL DEFAULT 'UNKNOWN',
    ADD COLUMN payment_pg_merchant_id VARCHAR(100),
    ADD COLUMN payment_pg_credential_ref VARCHAR(100),
    ADD CONSTRAINT ck_import_support_payment_pg_provenance CHECK (
        (payment_pg_environment = 'UNKNOWN'
            AND payment_pg_merchant_id IS NULL AND payment_pg_credential_ref IS NULL)
        OR (payment_pg_environment = 'TEST' AND payment_pg_credential_ref IS NOT NULL)
        OR (payment_pg_environment = 'LIVE' AND payment_pg_credential_ref IS NOT NULL
            AND payment_pg_merchant_id IS NOT NULL));

CREATE FUNCTION billing_guard_billing_key_provenance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.billing_key_pg_environment, NEW.billing_key_pg_merchant_id, NEW.billing_key_pg_credential_ref)
        IS NOT DISTINCT FROM
       (OLD.billing_key_pg_environment, OLD.billing_key_pg_merchant_id, OLD.billing_key_pg_credential_ref) THEN
        RETURN NEW;
    END IF;
    IF NEW.billing_key_encrypted IS NOT DISTINCT FROM OLD.billing_key_encrypted THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = 'billing key provenance is immutable for the same billing key';
    END IF;
    IF NEW.billing_key_encrypted IS NOT NULL AND NEW.billing_key_pg_environment = 'UNKNOWN' THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = 'a replacement billing key requires a known provenance';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_billing_key_provenance
    BEFORE UPDATE ON billing_customer
    FOR EACH ROW EXECUTE FUNCTION billing_guard_billing_key_provenance();

CREATE FUNCTION billing_guard_pg_provenance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.pg_environment, NEW.pg_merchant_id, NEW.pg_credential_ref)
        IS DISTINCT FROM (OLD.pg_environment, OLD.pg_merchant_id, OLD.pg_credential_ref) THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = TG_TABLE_NAME || ' provenance is immutable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_charge_attempt_provenance
    BEFORE UPDATE ON billing_charge_attempt
    FOR EACH ROW EXECUTE FUNCTION billing_guard_pg_provenance();

CREATE TRIGGER billing_guard_pending_key_deletion_provenance
    BEFORE UPDATE ON billing_pending_key_deletion
    FOR EACH ROW EXECUTE FUNCTION billing_guard_pg_provenance();

CREATE FUNCTION migration_guard_import_support_payment_provenance() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.payment_pg_environment, NEW.payment_pg_merchant_id, NEW.payment_pg_credential_ref)
        IS NOT DISTINCT FROM
       (OLD.payment_pg_environment, OLD.payment_pg_merchant_id, OLD.payment_pg_credential_ref) THEN
        RETURN NEW;
    END IF;
    IF OLD.payment_pg_environment <> 'UNKNOWN' THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = 'import support payment provenance is immutable';
    END IF;
    IF OLD.paid_at IS NOT NULL OR NEW.paid_at IS NULL THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = 'import support payment provenance is recorded only with the confirmed payment';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER migration_guard_import_support_payment_provenance
    BEFORE UPDATE ON import_support_request
    FOR EACH ROW EXECUTE FUNCTION migration_guard_import_support_payment_provenance();

COMMENT ON COLUMN billing_customer.billing_key_pg_environment IS '현재 빌링키를 발급한 결제대행 환경. 출처를 기록하기 전에 등록된 키와 키가 없는 행은 UNKNOWN이며 접두사로 추정해 바꾸지 않는다';
COMMENT ON COLUMN billing_customer.billing_key_pg_merchant_id IS '현재 빌링키를 발급한 상점 아이디. 설정값 또는 발급 응답의 상점';
COMMENT ON COLUMN billing_customer.billing_key_pg_credential_ref IS '현재 빌링키를 발급한 자격증명의 되돌릴 수 없는 지문';
COMMENT ON COLUMN billing_pending_key_deletion.pg_environment IS '폐기할 빌링키를 발급한 결제대행 환경. UNKNOWN이면 폐기 요청을 보내지 않는다';
COMMENT ON COLUMN billing_pending_key_deletion.pg_merchant_id IS '폐기할 빌링키를 발급한 상점 아이디';
COMMENT ON COLUMN billing_pending_key_deletion.pg_credential_ref IS '폐기할 빌링키를 발급한 자격증명의 지문';
COMMENT ON COLUMN billing_charge_attempt.pg_environment IS '청구를 보낸 결제대행 환경. 출처를 기록하기 전의 시도는 UNKNOWN이며 조회·취소·대사는 일치하는 자격증명으로만 보낸다';
COMMENT ON COLUMN billing_charge_attempt.pg_merchant_id IS '청구를 보낸 상점 아이디';
COMMENT ON COLUMN billing_charge_attempt.pg_credential_ref IS '청구를 보낸 자격증명의 지문';
COMMENT ON COLUMN import_support_request.payment_pg_environment IS '이전 지원 결제를 확정한 결제대행 환경. 결제 확정과 함께 한 번만 기록한다';
COMMENT ON COLUMN import_support_request.payment_pg_merchant_id IS '이전 지원 결제를 확정한 상점 아이디';
COMMENT ON COLUMN import_support_request.payment_pg_credential_ref IS '이전 지원 결제를 확정한 자격증명의 지문';
