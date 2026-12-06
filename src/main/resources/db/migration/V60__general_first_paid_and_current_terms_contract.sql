DO $$
DECLARE
    target record;
    dropped integer := 0;
BEGIN
    FOR target IN
        SELECT conname FROM pg_constraint
         WHERE conrelid = 'billing_flat_rate_contract'::regclass AND contype = 'c'
           AND (pg_get_constraintdef(oid) LIKE '%AWAITING_PAID_ELIGIBILITY_APPROVAL%'
                OR pg_get_constraintdef(oid) LIKE '%FLAT_RATE_CONTRACT_V1%')
    LOOP
        EXECUTE format('ALTER TABLE billing_flat_rate_contract DROP CONSTRAINT %I', target.conname);
        dropped := dropped + 1;
    END LOOP;
    IF dropped <> 2 THEN
        RAISE EXCEPTION 'expected the V54 contract kind and statement checks, found %', dropped;
    END IF;
END;
$$;

ALTER TABLE billing_flat_rate_contract
    ADD CONSTRAINT ck_billing_flat_rate_contract_statement_version
        CHECK (statement_version IN ('FLAT_RATE_CONTRACT_V1', 'FLAT_RATE_CONTRACT_V2')),
    ADD CONSTRAINT ck_billing_flat_rate_contract_kind_terms CHECK (
        (kind = 'LAUNCH_TRIAL_CONTINUATION' AND status = 'AWAITING_CHARGE_APPROVAL'
            AND seat_revision IS NOT NULL AND first_charge_eligible_at IS NOT NULL)
        OR (kind = 'GENERAL_FIRST_PAID' AND status = 'AWAITING_PAID_ELIGIBILITY_APPROVAL'
            AND seat_revision IS NULL AND first_charge_eligible_at IS NULL));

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
    RETURN NEW;
END;
$$;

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
     WHERE c.office_id = target_office
     ORDER BY (c.kind = 'LAUNCH_TRIAL_CONTINUATION') DESC, c.id
     LIMIT 1;
$$;

CREATE FUNCTION billing_general_first_paid_open(target_office bigint)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (SELECT FROM billing_launch_trial_entitlement WHERE office_id = target_office)
       AND NOT EXISTS (SELECT FROM promotion_grant WHERE office_id = target_office)
       AND (
           EXISTS (
               SELECT FROM billing_invoice i
                WHERE i.invoice_kind = 'SUBSCRIPTION' AND i.office_id = target_office
                  AND i.paid_at IS NOT NULL)
           OR EXISTS (
               SELECT FROM billing_launch_promotion_enrollment e
                WHERE e.office_id = target_office AND e.status = 'INELIGIBLE' AND e.offer = 'NONE'
                  AND NOT EXISTS (
                      SELECT FROM billing_launch_promotion_target t
                       WHERE (t.policy_version, t.registration_authority, t.real_estate_license_number)
                           = (e.policy_version, e.registration_authority, e.real_estate_license_number))));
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
     WHERE office_id = target_office AND kind = 'GENERAL_FIRST_PAID';
    IF FOUND AND occupied > contract_limit THEN
        RAISE EXCEPTION USING ERRCODE = '23P50', MESSAGE = 'office seat capacity exceeded';
    END IF;
END;
$$;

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
    IF TG_TABLE_NAME = 'subscription_purchase_consent' THEN
        IF NOT COALESCE(NEW.agreed, false) THEN
            RETURN NEW;
        END IF;
    END IF;
    not_before := billing_flat_rate_contract_charge_not_before(target_office);
    IF not_before IS NOT NULL AND (contract.kind = 'LAUNCH_TRIAL_CONTINUATION'
        OR billing_general_first_paid_open(target_office)) THEN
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

COMMENT ON TABLE billing_flat_rate_contract IS '대표의 정액 요금제 확정 기록이다. 계약 자체는 청구서, 결제, 빌링키 사용을 허가하지 않는다. 청구는 대표가 따로 기록한 유료 이어가기(자동 갱신) 동의가 있을 때만 확정 금액으로 할 수 있다. 이용권 이어가기 계약은 무료 기간 중이나 무료 종료 뒤 결제 전 상태에서 확정할 수 있고, 이용권 견적의 가격·약관이 바뀌었으면 현재 시행 중인 가격표의 새 견적으로 확정한다.';
COMMENT ON COLUMN billing_flat_rate_contract.status IS 'AWAITING_CHARGE_APPROVAL 또는 AWAITING_PAID_ELIGIBILITY_APPROVAL이다. 두 상태 모두 대표의 별도 자동 갱신 동의와 직접 승인한 첫 결제 전에는 청구하지 않는다는 뜻이며, 일반 첫 유료 계약의 승인은 그 동의와 첫 결제 성공이다.';
COMMENT ON COLUMN billing_flat_rate_contract.first_charge_eligible_at IS '이용권 이어가기의 무료 종료 시각 스냅샷이다. 무료 종료 뒤 확정한 계약은 과거 시각이 된다. 일반 첫 유료 계약은 NULL이며 확정 시각부터 동의할 수 있다. 실제 기준은 billing_flat_rate_contract_charge_not_before다.';
COMMENT ON COLUMN billing_flat_rate_contract.statement_version IS 'FLAT_RATE_CONTRACT_V1은 무료 기간 중 이용권 견적 그대로의 확정과 이전 일반 신청 문구, FLAT_RATE_CONTRACT_V2는 현재 가격표 기준의 새 견적·무료 종료 뒤 확정·일반 첫 유료 확정 문구다.';
COMMENT ON FUNCTION billing_general_first_paid_open(bigint) IS '일반 첫 유료 계약 사무소가 자동 갱신 동의와 첫 청구를 할 수 있는지 본다. 결제 완료된 구독 청구서가 있으면 이미 유료 고객이다. 아니면 출시 혜택 판정이 대상 없음 그대로이고 같은 등록번호의 특별 혜택 제안이 없으며 이용권·혜택 부여가 없어야 한다.';
COMMENT ON FUNCTION billing_validate_office_seats(bigint, bigint) IS '좌석 계약이 있으면 그 정원과 만료를, 좌석 계약 없이 일반 첫 유료 계약만 있으면 계약 정원을 넘는 승인을 막는다.';
COMMENT ON FUNCTION billing_flat_rate_contract_charge_not_before(bigint) IS '정액 계약의 가장 이른 동의·청구 시각이다. 이용권 이어가기는 무료 종료 시각, 일반 첫 유료 계약은 확정 시각이다.';
