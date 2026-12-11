-- 출시 유료 프로모션 계약 확정과 정상가 전환 동의의 "해지·환불 조건 확인" 두 번째 체크 기록과 V2 문구 버전.
-- 기존 V1 행과 문구는 바꾸지 않는다. 기록 컬럼은 계약·동의 행 불변 트리거가 그대로 보호한다.

ALTER TABLE billing_flat_rate_contract
    ADD COLUMN refund_terms_ack_code text,
    ADD COLUMN refund_terms_acknowledged_at timestamptz;

ALTER TABLE billing_flat_rate_paid_consent
    ADD COLUMN refund_terms_ack_code text,
    ADD COLUMN refund_terms_acknowledged_at timestamptz;

ALTER TABLE billing_flat_rate_contract
    DROP CONSTRAINT ck_billing_flat_rate_contract_statement_version,
    DROP CONSTRAINT ck_billing_flat_rate_contract_kind_terms;

ALTER TABLE billing_flat_rate_contract
    ADD CONSTRAINT ck_billing_flat_rate_contract_statement_version
        CHECK (statement_version IN ('FLAT_RATE_CONTRACT_V1', 'FLAT_RATE_CONTRACT_V2',
                                     'LAUNCH_PAID_PROMOTION_CONTRACT_V1',
                                     'LAUNCH_PAID_PROMOTION_CONTRACT_V2')),
    ADD CONSTRAINT ck_billing_flat_rate_contract_kind_terms CHECK (
        (kind = 'LAUNCH_TRIAL_CONTINUATION' AND status = 'AWAITING_CHARGE_APPROVAL'
            AND seat_revision IS NOT NULL AND first_charge_eligible_at IS NOT NULL
            AND statement_version NOT IN ('LAUNCH_PAID_PROMOTION_CONTRACT_V1',
                                          'LAUNCH_PAID_PROMOTION_CONTRACT_V2'))
        OR (kind = 'GENERAL_FIRST_PAID' AND status = 'AWAITING_PAID_ELIGIBILITY_APPROVAL'
            AND seat_revision IS NULL AND first_charge_eligible_at IS NULL
            AND statement_version NOT IN ('LAUNCH_PAID_PROMOTION_CONTRACT_V1',
                                          'LAUNCH_PAID_PROMOTION_CONTRACT_V2'))
        OR (kind = 'LAUNCH_PAID_PROMOTION' AND status = 'AWAITING_PROMOTION_FIRST_PAYMENT'
            AND seat_revision IS NULL AND first_charge_eligible_at IS NULL
            AND statement_version IN ('LAUNCH_PAID_PROMOTION_CONTRACT_V1',
                                      'LAUNCH_PAID_PROMOTION_CONTRACT_V2'))),
    ADD CONSTRAINT ck_billing_flat_rate_contract_refund_terms_ack CHECK (
        ((refund_terms_ack_code IS NULL) = (refund_terms_acknowledged_at IS NULL))
        AND (refund_terms_ack_code IS NULL
             OR (refund_terms_ack_code = 'REFUND_TERMS_ACK_V1'
                 AND refund_terms_acknowledged_at = confirmed_at))
        AND (statement_version <> 'LAUNCH_PAID_PROMOTION_CONTRACT_V2'
             OR refund_terms_ack_code IS NOT NULL));

ALTER TABLE billing_flat_rate_paid_consent
    DROP CONSTRAINT ck_billing_flat_rate_paid_consent_statement_version;

ALTER TABLE billing_flat_rate_paid_consent
    ADD CONSTRAINT ck_billing_flat_rate_paid_consent_statement_version
        CHECK (statement_version IN ('FLAT_RATE_PAID_CONVERSION_V1', 'FLAT_RATE_PAID_RECONSENT_V1',
                                     'LAUNCH_PAID_PROMOTION_CONSENT_V1', 'LAUNCH_RENEWAL_CONSENT_V2')),
    ADD CONSTRAINT ck_billing_flat_rate_paid_consent_refund_terms_ack CHECK (
        ((refund_terms_ack_code IS NULL) = (refund_terms_acknowledged_at IS NULL))
        AND (refund_terms_ack_code IS NULL
             OR (refund_terms_ack_code = 'REFUND_TERMS_ACK_V1'
                 AND refund_terms_acknowledged_at = recorded_at))
        AND (statement_version <> 'LAUNCH_RENEWAL_CONSENT_V2'
             OR refund_terms_ack_code IS NOT NULL));

COMMENT ON COLUMN billing_flat_rate_contract.refund_terms_ack_code IS '해지·환불 조건 확인 체크 문구 코드. LAUNCH_PAID_PROMOTION_CONTRACT_V2는 필수, V1은 비어 있을 수 있다.';
COMMENT ON COLUMN billing_flat_rate_paid_consent.refund_terms_ack_code IS '해지·환불 조건 확인 체크 문구 코드. LAUNCH_RENEWAL_CONSENT_V2는 필수, 그 밖의 문구는 비어 있을 수 있다.';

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
           AND NEW.statement_version IN ('LAUNCH_PAID_PROMOTION_CONSENT_V1', 'LAUNCH_RENEWAL_CONSENT_V2'))
       OR (contract.kind = 'LAUNCH_PAID_PROMOTION'
           AND NEW.statement_version NOT IN ('LAUNCH_PAID_PROMOTION_CONSENT_V1', 'FLAT_RATE_PAID_RECONSENT_V1',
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

