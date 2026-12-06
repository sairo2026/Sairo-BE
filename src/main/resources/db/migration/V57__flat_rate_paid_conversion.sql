CREATE TABLE billing_flat_rate_paid_consent (
    id uuid PRIMARY KEY,
    contract_id uuid NOT NULL REFERENCES billing_flat_rate_contract(id),
    office_id bigint NOT NULL REFERENCES office(id),
    subscription_id bigint NOT NULL REFERENCES subscription(id),
    consented_by_membership_id bigint NOT NULL,
    consented_by_user_id bigint NOT NULL REFERENCES app_user(id),
    terms_agreement_id bigint NOT NULL UNIQUE REFERENCES terms_agreement(id),
    purchase_consent_id bigint NOT NULL UNIQUE REFERENCES subscription_purchase_consent(id),
    billing_key_environment text NOT NULL CHECK (billing_key_environment IN ('TEST', 'LIVE')),
    statement_version text NOT NULL CHECK (statement_version IN ('FLAT_RATE_PAID_CONVERSION_V1', 'FLAT_RATE_PAID_RECONSENT_V1')),
    statement_text text NOT NULL CHECK (length(statement_text) BETWEEN 1 AND 2000),
    statement_hash char(64) NOT NULL,
    charge_not_before timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL,
    FOREIGN KEY (consented_by_membership_id, office_id) REFERENCES office_membership(id, office_id),
    CHECK (statement_hash = encode(sha256(convert_to(statement_text, 'UTF8')), 'hex')),
    CHECK (recorded_at >= charge_not_before)
);

CREATE INDEX ix_billing_flat_rate_paid_consent_contract
    ON billing_flat_rate_paid_consent (contract_id, recorded_at DESC);

CREATE FUNCTION billing_guard_flat_rate_paid_consent() RETURNS trigger LANGUAGE plpgsql AS $$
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
       OR contract.kind IS DISTINCT FROM 'LAUNCH_TRIAL_CONTINUATION'
       OR not_before IS NULL OR NEW.charge_not_before IS DISTINCT FROM not_before
       OR NEW.recorded_at < not_before
       OR NEW.consented_by_user_id IS DISTINCT FROM (
            SELECT m.user_id FROM office_membership m
             WHERE m.id = NEW.consented_by_membership_id AND m.office_id = NEW.office_id
               AND m.role = 'OWNER' AND m.status = 'APPROVED')
       OR NOT EXISTS (
            SELECT FROM subscription s
              JOIN billing_launch_trial_entitlement e ON e.subscription_id = s.id
              JOIN promotion_grant g ON g.id = e.grant_id
             WHERE s.id = NEW.subscription_id AND s.office_id = NEW.office_id
               AND e.office_id = NEW.office_id AND e.quote_id = contract.quote_id
               AND s.status IN ('PRE_PAYMENT', 'ACTIVE', 'PAST_DUE_GRACE', 'PAST_DUE_RESTRICTED')
               AND g.status IN ('CONVERSION_PENDING', 'ENDED'))
       OR NOT EXISTS (
            SELECT FROM subscription_purchase_consent pc
              JOIN terms_agreement ta ON ta.id = pc.terms_agreement_id
             WHERE pc.id = NEW.purchase_consent_id AND pc.subscription_id = NEW.subscription_id
               AND pc.terms_agreement_id = NEW.terms_agreement_id AND pc.agreed
               AND pc.user_id = NEW.consented_by_user_id
               AND ta.terms_code = contract.terms_code AND ta.terms_version = contract.terms_version
               AND ta.agreed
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

CREATE TRIGGER billing_guard_flat_rate_paid_consent
BEFORE INSERT OR UPDATE OR DELETE ON billing_flat_rate_paid_consent
FOR EACH ROW EXECUTE FUNCTION billing_guard_flat_rate_paid_consent();

CREATE OR REPLACE FUNCTION billing_block_legacy_purchase_for_flat_rate_contract()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target_office bigint;
    contract billing_flat_rate_contract%ROWTYPE;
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
    SELECT * INTO contract FROM billing_flat_rate_contract c WHERE c.office_id = target_office
     ORDER BY (c.kind = 'LAUNCH_TRIAL_CONTINUATION') DESC, c.id LIMIT 1;
    IF NOT FOUND THEN
        RETURN NEW;
    END IF;
    not_before := billing_flat_rate_contract_charge_not_before(target_office);
    IF contract.kind = 'LAUNCH_TRIAL_CONTINUATION' AND not_before IS NOT NULL THEN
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
                     WHERE pc.contract_id = contract.id
                       AND pc.purchase_consent_id = NEW.purchase_consent_id
                       AND pc.recorded_at = NEW.consented_at), false);
        ELSIF NOT COALESCE(NEW.agreed, false) THEN
            allowed := true;
        ELSE
            allowed := COALESCE(
                NEW.agreed
                AND NEW.total_amount_incl_vat = contract.monthly_amount_won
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

CREATE OR REPLACE FUNCTION billing_block_legacy_invoice_for_launch_trial() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target_office bigint;
BEGIN
    IF NEW.invoice_kind <> 'SUBSCRIPTION' THEN
        RETURN NEW;
    END IF;
    SELECT s.office_id INTO target_office FROM subscription s WHERE s.id = NEW.subscription_id;
    IF target_office IS NULL THEN
        RETURN NEW;
    END IF;
    IF NEW.office_id <> target_office THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'subscription invoice office does not match subscription';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || target_office, 0));
    IF EXISTS (SELECT FROM billing_launch_trial_entitlement e WHERE e.office_id = target_office) THEN
        IF NOT EXISTS (
            SELECT FROM billing_flat_rate_paid_consent pc
             WHERE pc.office_id = target_office
               AND pc.purchase_consent_id = NEW.purchase_consent_id) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch trial requires a separate paid transition';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

COMMENT ON TABLE billing_flat_rate_paid_consent IS 'Append-only owner decision to continue on a paid flat-rate contract after the launch free period has ended. It binds the exact server-rendered statement and a registered billing key environment. It is the only record that lets the flat-rate invoice route issue a subscription invoice.';
COMMENT ON COLUMN billing_flat_rate_paid_consent.purchase_consent_id IS 'Legacy subscription_purchase_consent row written in the same transaction. The plan label there is only SOLO for a personal plan and TEAM otherwise; the authoritative plan is on the contract.';
COMMENT ON COLUMN billing_flat_rate_paid_consent.charge_not_before IS 'Earliest charge time from billing_flat_rate_contract_charge_not_before when the consent was recorded.';

COMMENT ON TABLE billing_flat_rate_contract IS '대표의 정액 요금제 확정 기록이다. 계약 자체는 청구서, 결제, 빌링키 사용을 허가하지 않는다. 이용권 이어가기 계약은 무료 종료 뒤에 따로 기록되는 유료 이어가기 동의가 있을 때만 청구할 수 있고, 일반 후보는 별도 승인이 추가되기 전까지 청구 경로가 없다.';
COMMENT ON TABLE billing_flat_rate_quote IS '대표가 요청한 정액 요금제 견적이다. 요금제, 가격 개정, 점유 인원, 금액과 부가세, 유효 기간을 담고 수락 시각만 한 번 채울 수 있다. 수락은 구독, 혜택, 청구서, 결제를 시작하지 않는다.';
COMMENT ON TABLE billing_office_seat_fence IS '사무소별 좌석 계약 개정 번호를 직렬화하는 잠금용 행이다. 사무소 하나에 행 하나이며 revision은 좌석 계약이 바뀔 때 늘어난다.';
COMMENT ON TABLE operator_trusted_device IS '운영자가 신뢰 기기로 등록한 브라우저 기록이다. 마지막 활동 후 30일, 등록 후 90일 안에서만 유효하며 해제하면 revoked_at이 채워진다. 기기 표시 이름과 사용자 에이전트 해시만 저장한다.';
COMMENT ON TABLE operator_trusted_refresh_token IS '신뢰 기기 세션을 이어 주는 일회용 갱신 토큰의 해시다. 기기마다 사용하지 않은 토큰은 하나뿐이고, 사용하면 consumed_at이 채워진다. 토큰 원문은 저장하지 않는다.';
