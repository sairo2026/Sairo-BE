CREATE TABLE billing_flat_rate_price_version (
    plan_code text NOT NULL REFERENCES billing_seat_plan(code),
    revision integer NOT NULL CHECK (revision > 0),
    member_limit integer NOT NULL CHECK (member_limit > 0),
    displayed_monthly_amount_won bigint NOT NULL CHECK (displayed_monthly_amount_won BETWEEN 100 AND 1000000000),
    vat_included boolean NOT NULL,
    vat_rate_bp integer NOT NULL CHECK (vat_rate_bp BETWEEN 0 AND 10000),
    terms_code varchar(30) NOT NULL CHECK (terms_code = 'SUBSCRIPTION_PURCHASE'),
    terms_version varchar(20) NOT NULL,
    terms_content_hash char(64) NOT NULL CHECK (terms_content_hash ~ '^[0-9a-f]{64}$'),
    effective_at timestamptz NOT NULL,
    approval_reference text NOT NULL CHECK (length(btrim(approval_reference)) BETWEEN 1 AND 200),
    PRIMARY KEY (plan_code, revision),
    FOREIGN KEY (terms_code, terms_version) REFERENCES terms_catalog(terms_code, terms_version),
    CHECK (plan_code IN ('PERSONAL', 'PRO', 'BUSINESS'))
);

CREATE FUNCTION billing_require_approved_flat_rate_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'flat rate price version is immutable';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM billing_seat_plan p WHERE p.code = NEW.plan_code
          AND p.member_limit = NEW.member_limit
          AND (NEW.revision > 1 OR p.monthly_amount_won = NEW.displayed_monthly_amount_won)
    ) OR NOT EXISTS (
        SELECT 1 FROM terms_catalog t WHERE t.terms_code = NEW.terms_code
          AND t.terms_version = NEW.terms_version AND t.content_hash = NEW.terms_content_hash
          AND t.effective_at <= NEW.effective_at
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'flat rate price version does not match approved terms or seats';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_require_approved_flat_rate_version
BEFORE INSERT OR UPDATE OR DELETE ON billing_flat_rate_price_version
FOR EACH ROW EXECUTE FUNCTION billing_require_approved_flat_rate_version();

CREATE TABLE billing_flat_rate_quote (
    id uuid PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id),
    quoted_by_membership_id bigint NOT NULL,
    plan_code text NOT NULL,
    price_revision integer NOT NULL,
    occupied_seats bigint NOT NULL CHECK (occupied_seats > 0),
    total_amount_won bigint NOT NULL CHECK (total_amount_won >= 100),
    vat_amount_won bigint NOT NULL CHECK (vat_amount_won BETWEEN 0 AND total_amount_won),
    quoted_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > quoted_at),
    accepted_at timestamptz CHECK (accepted_at >= quoted_at AND accepted_at < expires_at),
    FOREIGN KEY (quoted_by_membership_id, office_id) REFERENCES office_membership(id, office_id),
    FOREIGN KEY (plan_code, price_revision) REFERENCES billing_flat_rate_price_version(plan_code, revision)
);

CREATE INDEX billing_flat_rate_quote_office_idx ON billing_flat_rate_quote (office_id, quoted_at DESC);

CREATE FUNCTION billing_guard_flat_rate_quote_acceptance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.accepted_at IS NOT NULL OR NEW.accepted_at IS NULL
       OR (to_jsonb(NEW) - 'accepted_at') <> (to_jsonb(OLD) - 'accepted_at') THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'only initial quote acceptance is allowed';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_flat_rate_quote_acceptance
BEFORE UPDATE ON billing_flat_rate_quote
FOR EACH ROW EXECUTE FUNCTION billing_guard_flat_rate_quote_acceptance();

COMMENT ON TABLE billing_flat_rate_price_version IS 'Explicitly approved prospective prices. This migration publishes no offer or purchase terms.';
COMMENT ON COLUMN billing_flat_rate_quote.accepted_at IS 'Owner quote acceptance. It does not activate a subscription, consume a promotion, issue an invoice or authorize a charge.';
