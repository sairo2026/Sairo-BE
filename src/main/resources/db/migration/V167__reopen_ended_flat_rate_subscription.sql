SET LOCAL lock_timeout = '3s';

ALTER TABLE billing_flat_rate_contract
    ADD COLUMN contract_round integer NOT NULL DEFAULT 1,
    ADD CONSTRAINT ck_billing_flat_rate_contract_round
        CHECK (contract_round = 1 OR (contract_round > 1 AND kind = 'GENERAL_FIRST_PAID')),
    ADD CONSTRAINT uq_billing_flat_rate_contract_round UNIQUE (office_id, kind, contract_round),
    DROP CONSTRAINT billing_flat_rate_contract_office_id_kind_key;

CREATE TABLE billing_flat_rate_contract_closure (
    contract_id uuid PRIMARY KEY REFERENCES billing_flat_rate_contract(id),
    office_id bigint NOT NULL REFERENCES office(id),
    subscription_id bigint NOT NULL REFERENCES subscription(id),
    subscription_ended_at timestamptz NOT NULL,
    closed_by_membership_id bigint NOT NULL,
    closed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (closed_by_membership_id, office_id) REFERENCES office_membership(id, office_id)
);

CREATE INDEX ix_billing_flat_rate_contract_closure_office
    ON billing_flat_rate_contract_closure (office_id);

CREATE FUNCTION billing_guard_flat_rate_contract_closure() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'flat rate contract closure is durable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    NEW.closed_at := clock_timestamp();
    IF NOT EXISTS (
        SELECT FROM billing_flat_rate_contract c
          JOIN subscription s ON s.id = NEW.subscription_id AND s.office_id = c.office_id
          JOIN office_membership m ON m.id = NEW.closed_by_membership_id AND m.office_id = c.office_id
         WHERE c.id = NEW.contract_id AND c.office_id = NEW.office_id
           AND c.kind IN ('GENERAL_FIRST_PAID', 'LAUNCH_PAID_PROMOTION')
           AND NOT billing_launch_paid_promotion_withdrawn(c.id)
           AND s.status = 'ENDED' AND s.ended_at = NEW.subscription_ended_at
           AND m.role = 'OWNER' AND m.status = 'APPROVED') THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'flat rate contract closure requires an ended subscription';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_flat_rate_contract_closure
BEFORE INSERT OR UPDATE OR DELETE ON billing_flat_rate_contract_closure
FOR EACH ROW EXECUTE FUNCTION billing_guard_flat_rate_contract_closure();

CREATE FUNCTION billing_flat_rate_contract_ended(target_contract uuid)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM billing_flat_rate_contract_closure x WHERE x.contract_id = target_contract);
$$;

CREATE FUNCTION billing_cancellation_superseded(target_subscription bigint, requested timestamptz)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM billing_flat_rate_contract c
          JOIN subscription s ON s.office_id = c.office_id
         WHERE s.id = target_subscription AND c.contract_round > 1 AND c.confirmed_at > requested);
$$;

CREATE FUNCTION billing_resubscription_contract_valid(n billing_flat_rate_contract)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM office o
          JOIN subscription s ON s.office_id = o.id
         WHERE o.id = n.office_id AND o.closed_at IS NULL
           AND s.status = 'ENDED' AND s.ended_at IS NOT NULL
           AND n.confirmed_at >= s.ended_at
           AND n.confirmed_at < s.ended_at + interval '30 days'
           AND n.kind = 'GENERAL_FIRST_PAID'
           AND n.contract_round = (
               SELECT max(c.contract_round) + 1 FROM billing_flat_rate_contract c
                WHERE c.office_id = o.id)
           AND NOT EXISTS (
               SELECT FROM billing_flat_rate_contract c
                WHERE c.office_id = o.id
                  AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                  AND NOT billing_flat_rate_contract_ended(c.id))
           AND EXISTS (
               SELECT FROM billing_flat_rate_contract_closure x WHERE x.office_id = o.id)
           AND billing_general_first_paid_open(o.id)
           AND NOT EXISTS (SELECT FROM billing_start_customer_agreement WHERE office_id = o.id)
           AND NOT EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = o.id)
           AND NOT EXISTS (
               SELECT FROM billing_launch_paid_promotion_benefit b
                WHERE b.office_id = o.id AND b.free_period_ends_at > n.confirmed_at
                  AND NOT billing_launch_paid_promotion_refund_closed(b.contract_id))
           AND NOT EXISTS (
               SELECT FROM billing_invoice i
                WHERE i.invoice_kind = 'SUBSCRIPTION' AND i.subscription_id = s.id
                  AND i.status IN ('UNBILLED', 'PROCESSING', 'VERIFYING', 'FAILED'))
           AND NOT EXISTS (
               SELECT FROM refund_request r
                WHERE r.office_id = o.id AND r.status NOT IN ('REJECTED', 'COMPLETED', 'FAILED'))
           AND NOT EXISTS (
               SELECT FROM billing_reconciliation_entry e
                WHERE e.office_id = o.id AND e.resolved_at IS NULL
                  AND (e.status = 'PG_ONLY'
                       OR (e.status = 'VERIFYING' AND e.refund_request_id IS NULL
                           AND EXISTS (
                               SELECT FROM billing_charge_attempt a
                                WHERE a.pg_order_id = e.pg_order_id AND a.result <> 'SUCCESS')))));
$$;

CREATE OR REPLACE FUNCTION billing_guard_flat_rate_contract() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'flat rate contract is immutable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    IF NEW.contract_round > 1 THEN
        IF NEW.occupied_seats <> billing_count_office_seats(NEW.office_id)
           OR NOT billing_flat_rate_quote_snapshot_matches(NEW) THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'flat rate contract does not match its approved records';
        END IF;
        IF NOT billing_resubscription_contract_valid(NEW) THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'office is not a confirmed resubscription candidate';
        END IF;
        RETURN NEW;
    END IF;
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
       AND NOT billing_flat_rate_contract_ended(c.id)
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
       AND NOT billing_flat_rate_contract_ended(id)
     ORDER BY member_limit LIMIT 1;
    IF FOUND AND occupied > contract_limit THEN
        RAISE EXCEPTION USING ERRCODE = '23P50', MESSAGE = 'office seat capacity exceeded';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION billing_launch_paid_promotion_open(target_office bigint)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM billing_flat_rate_contract c
          JOIN office o ON o.id = c.office_id
         WHERE c.office_id = target_office AND c.kind = 'LAUNCH_PAID_PROMOTION'
           AND o.closed_at IS NULL
           AND NOT billing_launch_paid_promotion_withdrawn(c.id)
           AND NOT billing_launch_paid_promotion_refund_closed(c.id)
           AND NOT billing_flat_rate_contract_ended(c.id)
           AND NOT EXISTS (SELECT FROM billing_launch_trial_entitlement WHERE office_id = c.office_id)
           AND NOT EXISTS (SELECT FROM promotion_grant WHERE office_id = c.office_id)
           AND NOT EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = c.office_id)
           AND NOT EXISTS (SELECT FROM billing_start_customer_agreement WHERE office_id = c.office_id)
           AND (EXISTS (SELECT FROM billing_launch_paid_promotion_benefit b WHERE b.contract_id = c.id)
                OR billing_launch_paid_promotion_first_payment_deadline(c.id) IS NULL
                OR billing_launch_paid_promotion_first_payment_deadline(c.id) > clock_timestamp()));
$$;

CREATE OR REPLACE FUNCTION billing_block_launch_paid_promotion_free_period_invoice() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.invoice_kind = 'SUBSCRIPTION' AND EXISTS (
        SELECT FROM billing_launch_paid_promotion_benefit b
         WHERE b.office_id = NEW.office_id AND b.first_invoice_id <> NEW.id
           AND NEW.billing_period_start < b.free_period_ends_at
           AND NEW.billing_period_end > b.paid_period_ends_at
           AND NOT billing_flat_rate_contract_ended(b.contract_id)) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'launch paid promotion free period cannot be invoiced';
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
       AND NOT billing_flat_rate_contract_ended(c.id)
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
                       AND (s.status IN ('PRE_PAYMENT', 'ACTIVE', 'PAST_DUE_GRACE',
                                         'PAST_DUE_RESTRICTED')
                            OR (s.status = 'ENDED' AND contract.contract_round > 1))), false);
        END IF;
    END IF;
    IF NOT allowed THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = 'flat rate contract requires a separately approved paid route';
    END IF;
    RETURN NEW;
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
       OR billing_flat_rate_contract_ended(contract.id)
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
                   AND (s.status IN ('PRE_PAYMENT', 'ACTIVE', 'PAST_DUE_GRACE', 'PAST_DUE_RESTRICTED')
                        OR (s.status = 'ENDED' AND contract.contract_round > 1)))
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

REVOKE ALL ON TABLE billing_flat_rate_contract_closure FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_member_runtime') THEN
        GRANT SELECT, INSERT ON billing_flat_rate_contract_closure TO sairo_member_runtime;
    END IF;
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_operator_runtime') THEN
        GRANT SELECT ON billing_flat_rate_contract_closure TO sairo_operator_runtime;
    END IF;
END;
$$;

COMMENT ON TABLE billing_flat_rate_contract_closure IS '끝난 구독의 정액 계약을 대표가 다시 구독하면서 닫은 기록이다. 추가만 되며 고치거나 지울 수 없다';
COMMENT ON COLUMN billing_flat_rate_contract.contract_round IS '사무소의 계약 회차다. 2 이상은 끝난 구독을 정가로 다시 시작한 계약이다';
