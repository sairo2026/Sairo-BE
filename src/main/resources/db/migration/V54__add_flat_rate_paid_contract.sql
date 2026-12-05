CREATE TABLE billing_flat_rate_contract (
    id uuid PRIMARY KEY,
    office_id bigint NOT NULL UNIQUE REFERENCES office(id),
    kind text NOT NULL CHECK (kind IN ('LAUNCH_TRIAL_CONTINUATION', 'GENERAL_FIRST_PAID')),
    quote_id uuid NOT NULL UNIQUE,
    confirmed_by_membership_id bigint NOT NULL,
    confirmed_by_user_id bigint NOT NULL REFERENCES app_user(id),
    seat_revision bigint,
    plan_code text NOT NULL,
    price_revision integer NOT NULL,
    member_limit integer NOT NULL CHECK (member_limit > 0),
    occupied_seats bigint NOT NULL CHECK (occupied_seats > 0 AND occupied_seats <= member_limit),
    monthly_amount_won bigint NOT NULL CHECK (monthly_amount_won >= 100),
    vat_amount_won bigint NOT NULL CHECK (vat_amount_won BETWEEN 0 AND monthly_amount_won),
    vat_rate_bp integer NOT NULL CHECK (vat_rate_bp BETWEEN 0 AND 10000),
    terms_code varchar(30) NOT NULL CHECK (terms_code = 'SUBSCRIPTION_PURCHASE'),
    terms_version varchar(20) NOT NULL,
    terms_content_hash char(64) NOT NULL CHECK (terms_content_hash ~ '^[0-9a-f]{64}$'),
    statement_version text NOT NULL CHECK (statement_version = 'FLAT_RATE_CONTRACT_V1'),
    statement_text text NOT NULL CHECK (length(statement_text) BETWEEN 1 AND 2000),
    statement_hash char(64) NOT NULL,
    first_charge_eligible_at timestamptz,
    confirmed_at timestamptz NOT NULL,
    status text NOT NULL,
    FOREIGN KEY (quote_id, office_id) REFERENCES billing_flat_rate_quote(id, office_id),
    FOREIGN KEY (confirmed_by_membership_id, office_id) REFERENCES office_membership(id, office_id),
    FOREIGN KEY (office_id, seat_revision) REFERENCES billing_office_seat_term(office_id, revision),
    FOREIGN KEY (plan_code, price_revision) REFERENCES billing_flat_rate_price_version(plan_code, revision),
    FOREIGN KEY (terms_code, terms_version) REFERENCES terms_catalog(terms_code, terms_version),
    CHECK (statement_hash = encode(sha256(convert_to(statement_text, 'UTF8')), 'hex')),
    CHECK (
        (kind = 'LAUNCH_TRIAL_CONTINUATION' AND status = 'AWAITING_CHARGE_APPROVAL'
            AND seat_revision IS NOT NULL AND first_charge_eligible_at > confirmed_at)
        OR (kind = 'GENERAL_FIRST_PAID' AND status = 'AWAITING_PAID_ELIGIBILITY_APPROVAL'
            AND seat_revision IS NULL AND first_charge_eligible_at IS NULL)
    )
);

CREATE FUNCTION billing_flat_rate_quote_snapshot_matches(c billing_flat_rate_contract) RETURNS boolean
LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM billing_flat_rate_quote q
          JOIN billing_flat_rate_price_version p ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
          JOIN terms_catalog t ON (t.terms_code, t.terms_version) = (p.terms_code, p.terms_version)
          JOIN office o ON o.id = q.office_id
          JOIN office_membership m ON m.id = q.quoted_by_membership_id AND m.office_id = q.office_id
          JOIN app_user u ON u.id = m.user_id
         WHERE q.id = c.quote_id AND q.office_id = c.office_id
           AND q.accepted_at IS NOT NULL AND q.accepted_at <= c.confirmed_at
           AND q.quoted_by_membership_id = c.confirmed_by_membership_id
           AND (q.plan_code, q.price_revision) = (c.plan_code, c.price_revision)
           AND q.total_amount_won = c.monthly_amount_won AND q.vat_amount_won = c.vat_amount_won
           AND p.vat_included AND p.displayed_monthly_amount_won = c.monthly_amount_won
           AND p.member_limit = c.member_limit AND p.vat_rate_bp = c.vat_rate_bp
           AND p.effective_at <= c.confirmed_at
           AND (p.terms_code, p.terms_version, p.terms_content_hash)
               = (c.terms_code, c.terms_version, c.terms_content_hash)
           AND t.content_hash = c.terms_content_hash AND t.effective_at <= c.confirmed_at
           AND NOT EXISTS (
               SELECT FROM billing_flat_rate_price_version newer
                WHERE newer.plan_code = p.plan_code AND newer.effective_at <= c.confirmed_at
                  AND (newer.effective_at, newer.revision) > (p.effective_at, p.revision))
           AND o.closed_at IS NULL
           AND m.role = 'OWNER' AND m.status = 'APPROVED' AND m.user_id = c.confirmed_by_user_id
           AND u.account_status = 'ACTIVE'
    );
$$;

CREATE FUNCTION billing_guard_flat_rate_contract() RETURNS trigger LANGUAGE plpgsql AS $$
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
         WHERE e.office_id = NEW.office_id AND e.quote_id = NEW.quote_id
           AND e.seat_revision = NEW.seat_revision
           AND st.expires_at IS NULL AND st.plan_code = NEW.plan_code
           AND st.member_limit = NEW.member_limit AND st.monthly_amount_won = NEW.monthly_amount_won
           AND (st.terms_code, st.terms_version, st.terms_content_hash)
               = (NEW.terms_code, NEW.terms_version, NEW.terms_content_hash)
           AND g.status = 'ACTIVE' AND g.free_ends_at = NEW.first_charge_eligible_at
           AND NEW.confirmed_at < g.free_ends_at
           AND s.status = 'TRIAL' AND s.trial_ends_at = g.free_ends_at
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
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'office is not a confirmed general paid candidate';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_flat_rate_contract
BEFORE INSERT OR UPDATE OR DELETE ON billing_flat_rate_contract
FOR EACH ROW EXECUTE FUNCTION billing_guard_flat_rate_contract();

CREATE FUNCTION billing_block_legacy_purchase_for_flat_rate_contract() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target_office bigint;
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
    IF EXISTS (SELECT FROM billing_flat_rate_contract c WHERE c.office_id = target_office) THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'flat rate contract requires a separately approved paid route';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_block_legacy_invoice_for_flat_rate_contract
BEFORE INSERT OR UPDATE OF invoice_kind, office_id, subscription_id ON billing_invoice
FOR EACH ROW EXECUTE FUNCTION billing_block_legacy_purchase_for_flat_rate_contract();

CREATE TRIGGER billing_block_legacy_consent_for_flat_rate_contract
BEFORE INSERT OR UPDATE OF subscription_id ON subscription_purchase_consent
FOR EACH ROW EXECUTE FUNCTION billing_block_legacy_purchase_for_flat_rate_contract();

CREATE FUNCTION billing_flat_rate_contract_charge_not_before(target_office bigint)
RETURNS timestamptz LANGUAGE sql STABLE AS $$
    SELECT CASE WHEN c.kind = 'LAUNCH_TRIAL_CONTINUATION'
                THEN greatest(c.first_charge_eligible_at, g.free_ends_at, s.trial_ends_at,
                              s.first_billing_scheduled_at)
           END
      FROM billing_flat_rate_contract c
      LEFT JOIN billing_launch_trial_entitlement e
        ON c.kind = 'LAUNCH_TRIAL_CONTINUATION' AND e.office_id = c.office_id AND e.quote_id = c.quote_id
      LEFT JOIN promotion_grant g ON g.id = e.grant_id
      LEFT JOIN subscription s ON s.id = e.subscription_id
     WHERE c.office_id = target_office;
$$;

COMMENT ON TABLE billing_flat_rate_contract IS 'Immutable owner confirmation of future paid flat-rate terms. It authorizes no invoice, charge, billing key use or funds movement; charging needs a separately approved route and migration.';
COMMENT ON COLUMN billing_flat_rate_contract.kind IS 'LAUNCH_TRIAL_CONTINUATION follows an issued launch trial. GENERAL_FIRST_PAID is a first paid candidate for an office verified as not eligible for the launch benefit, with no other free period, grant, seat term or legacy purchase.';
COMMENT ON COLUMN billing_flat_rate_contract.status IS 'AWAITING_CHARGE_APPROVAL or AWAITING_PAID_ELIGIBILITY_APPROVAL only. A general candidate is not an approved paid customer until a reviewed campaign decision and gateway route add a transition.';
COMMENT ON COLUMN billing_flat_rate_contract.first_charge_eligible_at IS 'Trial end snapshot for a trial continuation; NULL for a general candidate, which has no charge schedule. The effective earliest charge time is billing_flat_rate_contract_charge_not_before.';
COMMENT ON COLUMN billing_flat_rate_contract.statement_text IS 'Exact server-rendered confirmation text shown to the owner. It contains no personal data.';
