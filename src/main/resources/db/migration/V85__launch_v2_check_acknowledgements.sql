-- 출시 유료 프로모션 V2 문구의 체크 항목별 문구 코드와 확인 시각 기록, 최초 구매 동의 V2 문구 버전.
-- 기존 V1·V2 후보 행과 문구는 바꾸지 않는다. 새 컬럼도 계약·동의 행 불변 트리거가 그대로 보호한다.

ALTER TABLE billing_flat_rate_contract
    ADD COLUMN primary_ack_code text,
    ADD COLUMN primary_acknowledged_at timestamptz;

ALTER TABLE billing_flat_rate_paid_consent
    ADD COLUMN primary_ack_code text,
    ADD COLUMN primary_acknowledged_at timestamptz;

ALTER TABLE billing_flat_rate_contract
    DROP CONSTRAINT ck_billing_flat_rate_contract_refund_terms_ack;

ALTER TABLE billing_flat_rate_contract
    ADD CONSTRAINT ck_billing_flat_rate_contract_refund_terms_ack CHECK (
        ((refund_terms_ack_code IS NULL) = (refund_terms_acknowledged_at IS NULL))
        AND (refund_terms_ack_code IS NULL
             OR (refund_terms_ack_code IN ('REFUND_TERMS_ACK_V1', 'CHECK_REFUND_TERMS_V2')
                 AND refund_terms_acknowledged_at = confirmed_at))
        AND (statement_version <> 'LAUNCH_PAID_PROMOTION_CONTRACT_V2'
             OR refund_terms_ack_code IS NOT NULL)),
    ADD CONSTRAINT ck_billing_flat_rate_contract_primary_ack CHECK (
        ((primary_ack_code IS NULL) = (primary_acknowledged_at IS NULL))
        AND (primary_ack_code IS NULL
             OR (primary_ack_code = 'CHECK_FIRST_PAYMENT_V2'
                 AND primary_acknowledged_at = confirmed_at))),
    ADD CONSTRAINT ck_billing_flat_rate_contract_check_pair CHECK (
        (statement_version = 'LAUNCH_PAID_PROMOTION_CONTRACT_V2'
         AND primary_ack_code IS NOT DISTINCT FROM 'CHECK_FIRST_PAYMENT_V2'
         AND refund_terms_ack_code IS NOT DISTINCT FROM 'CHECK_REFUND_TERMS_V2')
        OR (statement_version <> 'LAUNCH_PAID_PROMOTION_CONTRACT_V2'
            AND primary_ack_code IS NULL
            AND refund_terms_ack_code IS DISTINCT FROM 'CHECK_REFUND_TERMS_V2')) NOT VALID;

ALTER TABLE billing_flat_rate_paid_consent
    DROP CONSTRAINT ck_billing_flat_rate_paid_consent_statement_version,
    DROP CONSTRAINT ck_billing_flat_rate_paid_consent_refund_terms_ack;

ALTER TABLE billing_flat_rate_paid_consent
    ADD CONSTRAINT ck_billing_flat_rate_paid_consent_statement_version
        CHECK (statement_version IN ('FLAT_RATE_PAID_CONVERSION_V1', 'FLAT_RATE_PAID_RECONSENT_V1',
                                     'LAUNCH_PAID_PROMOTION_CONSENT_V1',
                                     'LAUNCH_PAID_PROMOTION_CONSENT_V2',
                                     'LAUNCH_RENEWAL_CONSENT_V2')),
    ADD CONSTRAINT ck_billing_flat_rate_paid_consent_refund_terms_ack CHECK (
        ((refund_terms_ack_code IS NULL) = (refund_terms_acknowledged_at IS NULL))
        AND (refund_terms_ack_code IS NULL
             OR (refund_terms_ack_code IN ('REFUND_TERMS_ACK_V1', 'CHECK_REFUND_TERMS_V2')
                 AND refund_terms_acknowledged_at = recorded_at))
        AND (statement_version NOT IN ('LAUNCH_PAID_PROMOTION_CONSENT_V2',
                                       'LAUNCH_RENEWAL_CONSENT_V2')
             OR refund_terms_ack_code IS NOT NULL)),
    ADD CONSTRAINT ck_billing_flat_rate_paid_consent_primary_ack CHECK (
        ((primary_ack_code IS NULL) = (primary_acknowledged_at IS NULL))
        AND (primary_ack_code IS NULL
             OR (primary_ack_code IN ('CHECK_FIRST_PAYMENT_V2', 'CHECK_CONVERSION_V2')
                 AND primary_acknowledged_at = recorded_at))),
    ADD CONSTRAINT ck_billing_flat_rate_paid_consent_check_pair CHECK (
        (statement_version = 'LAUNCH_PAID_PROMOTION_CONSENT_V2'
         AND primary_ack_code IS NOT DISTINCT FROM 'CHECK_FIRST_PAYMENT_V2'
         AND refund_terms_ack_code IS NOT DISTINCT FROM 'CHECK_REFUND_TERMS_V2')
        OR (statement_version = 'LAUNCH_RENEWAL_CONSENT_V2'
            AND primary_ack_code IS NOT DISTINCT FROM 'CHECK_CONVERSION_V2'
            AND refund_terms_ack_code IS NOT DISTINCT FROM 'CHECK_REFUND_TERMS_V2')
        OR (statement_version NOT IN ('LAUNCH_PAID_PROMOTION_CONSENT_V2',
                                      'LAUNCH_RENEWAL_CONSENT_V2')
            AND primary_ack_code IS NULL
            AND refund_terms_ack_code IS DISTINCT FROM 'CHECK_REFUND_TERMS_V2')) NOT VALID;

COMMENT ON COLUMN billing_flat_rate_contract.primary_ack_code IS '첫 결제 조건 확인 체크 문구 코드. 새 V2 계약은 CHECK_FIRST_PAYMENT_V2가 필수이고 그 밖의 문구는 비어 있다.';
COMMENT ON COLUMN billing_flat_rate_paid_consent.primary_ack_code IS '첫 결제 조건(최초 구매 동의 V2) 또는 정상 요금 전환(전환 동의 V2) 확인 체크 문구 코드. 그 밖의 문구는 비어 있다.';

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
           AND NEW.statement_version IN ('LAUNCH_PAID_PROMOTION_CONSENT_V1',
                                         'LAUNCH_PAID_PROMOTION_CONSENT_V2',
                                         'LAUNCH_RENEWAL_CONSENT_V2'))
       OR (contract.kind = 'LAUNCH_PAID_PROMOTION'
           AND NEW.statement_version NOT IN ('LAUNCH_PAID_PROMOTION_CONSENT_V1',
                                             'LAUNCH_PAID_PROMOTION_CONSENT_V2',
                                             'FLAT_RATE_PAID_RECONSENT_V1',
                                             'LAUNCH_RENEWAL_CONSENT_V2'))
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
