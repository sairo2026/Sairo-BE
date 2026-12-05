ALTER TABLE billing_launch_trial_entitlement
    ADD CONSTRAINT uq_launch_trial_entitlement_office_quote UNIQUE (office_id, quote_id);

CREATE TABLE billing_flat_rate_contract (
    id uuid PRIMARY KEY,
    office_id bigint NOT NULL UNIQUE,
    quote_id uuid NOT NULL UNIQUE,
    confirmed_by_membership_id bigint NOT NULL,
    confirmed_by_user_id bigint NOT NULL REFERENCES app_user(id),
    seat_revision bigint NOT NULL,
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
    first_charge_eligible_at timestamptz NOT NULL,
    confirmed_at timestamptz NOT NULL,
    status text NOT NULL DEFAULT 'AWAITING_CHARGE_APPROVAL' CHECK (status = 'AWAITING_CHARGE_APPROVAL'),
    FOREIGN KEY (office_id, quote_id) REFERENCES billing_launch_trial_entitlement(office_id, quote_id),
    FOREIGN KEY (quote_id, office_id) REFERENCES billing_flat_rate_quote(id, office_id),
    FOREIGN KEY (confirmed_by_membership_id, office_id) REFERENCES office_membership(id, office_id),
    FOREIGN KEY (office_id, seat_revision) REFERENCES billing_office_seat_term(office_id, revision),
    FOREIGN KEY (plan_code, price_revision) REFERENCES billing_flat_rate_price_version(plan_code, revision),
    FOREIGN KEY (terms_code, terms_version) REFERENCES terms_catalog(terms_code, terms_version),
    CHECK (statement_hash = encode(sha256(convert_to(statement_text, 'UTF8')), 'hex')),
    CHECK (first_charge_eligible_at > confirmed_at)
);

CREATE FUNCTION billing_guard_flat_rate_contract() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'flat rate contract is immutable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    IF EXISTS (
        SELECT FROM billing_invoice i
         WHERE i.invoice_kind = 'SUBSCRIPTION' AND i.office_id = NEW.office_id
    ) OR NEW.occupied_seats <> billing_count_office_seats(NEW.office_id) OR NOT EXISTS (
        SELECT FROM billing_launch_trial_entitlement e
          JOIN billing_flat_rate_quote q ON q.id = e.quote_id AND q.office_id = e.office_id
          JOIN billing_flat_rate_price_version p ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
          JOIN terms_catalog t ON (t.terms_code, t.terms_version) = (p.terms_code, p.terms_version)
          JOIN billing_office_seat_term st ON st.office_id = e.office_id AND st.revision = e.seat_revision
          JOIN promotion_grant g ON g.id = e.grant_id AND g.office_id = e.office_id
          JOIN subscription s ON s.id = e.subscription_id AND s.office_id = e.office_id
          JOIN office o ON o.id = e.office_id
          JOIN office_membership m ON m.id = q.quoted_by_membership_id AND m.office_id = e.office_id
          JOIN app_user u ON u.id = m.user_id
         WHERE e.office_id = NEW.office_id AND e.quote_id = NEW.quote_id
           AND e.seat_revision = NEW.seat_revision
           AND q.accepted_at IS NOT NULL AND q.accepted_at <= NEW.confirmed_at
           AND q.quoted_by_membership_id = NEW.confirmed_by_membership_id
           AND (q.plan_code, q.price_revision) = (NEW.plan_code, NEW.price_revision)
           AND q.total_amount_won = NEW.monthly_amount_won AND q.vat_amount_won = NEW.vat_amount_won
           AND p.vat_included AND p.displayed_monthly_amount_won = NEW.monthly_amount_won
           AND p.member_limit = NEW.member_limit AND p.vat_rate_bp = NEW.vat_rate_bp
           AND p.effective_at <= NEW.confirmed_at
           AND (p.terms_code, p.terms_version, p.terms_content_hash)
               = (NEW.terms_code, NEW.terms_version, NEW.terms_content_hash)
           AND t.content_hash = NEW.terms_content_hash AND t.effective_at <= NEW.confirmed_at
           AND NOT EXISTS (
               SELECT FROM billing_flat_rate_price_version newer
                WHERE newer.plan_code = p.plan_code AND newer.effective_at <= NEW.confirmed_at
                  AND (newer.effective_at, newer.revision) > (p.effective_at, p.revision))
           AND st.expires_at IS NULL AND st.plan_code = NEW.plan_code
           AND st.member_limit = NEW.member_limit AND st.monthly_amount_won = NEW.monthly_amount_won
           AND (st.terms_code, st.terms_version, st.terms_content_hash)
               = (NEW.terms_code, NEW.terms_version, NEW.terms_content_hash)
           AND g.status = 'ACTIVE' AND g.free_ends_at = NEW.first_charge_eligible_at
           AND NEW.confirmed_at < g.free_ends_at
           AND s.status = 'TRIAL' AND s.trial_ends_at = g.free_ends_at
           AND o.closed_at IS NULL
           AND m.role = 'OWNER' AND m.status = 'APPROVED' AND m.user_id = NEW.confirmed_by_user_id
           AND u.account_status = 'ACTIVE'
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'flat rate contract does not match its approved records';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_flat_rate_contract
BEFORE INSERT OR UPDATE OR DELETE ON billing_flat_rate_contract
FOR EACH ROW EXECUTE FUNCTION billing_guard_flat_rate_contract();

CREATE FUNCTION billing_flat_rate_contract_charge_not_before(target_office bigint)
RETURNS timestamptz LANGUAGE sql STABLE AS $$
    SELECT greatest(c.first_charge_eligible_at, g.free_ends_at, s.trial_ends_at, s.first_billing_scheduled_at)
      FROM billing_flat_rate_contract c
      JOIN billing_launch_trial_entitlement e ON e.office_id = c.office_id AND e.quote_id = c.quote_id
      JOIN promotion_grant g ON g.id = e.grant_id
      JOIN subscription s ON s.id = e.subscription_id
     WHERE c.office_id = target_office;
$$;

COMMENT ON TABLE billing_flat_rate_contract IS 'Immutable owner confirmation of future paid flat-rate terms after the launch trial. It authorizes no invoice, charge, billing key use or funds movement; charging needs a separately approved route and migration.';
COMMENT ON COLUMN billing_flat_rate_contract.status IS 'Only AWAITING_CHARGE_APPROVAL is allowed until legal, production and live gateway approval adds a reviewed transition.';
COMMENT ON COLUMN billing_flat_rate_contract.first_charge_eligible_at IS 'Trial end snapshot at confirmation. The effective earliest charge time is billing_flat_rate_contract_charge_not_before, which never precedes a later trial extension.';
COMMENT ON COLUMN billing_flat_rate_contract.statement_text IS 'Exact server-rendered confirmation text shown to the owner. It contains no personal data.';
