ALTER TABLE billing_flat_rate_quote
    ADD CONSTRAINT uq_flat_rate_quote_id_office UNIQUE (id, office_id);

ALTER TABLE promotion_grant
    ADD CONSTRAINT uq_promotion_grant_id_office_subscription UNIQUE (id, office_id, subscription_id);

CREATE TABLE billing_launch_trial_entitlement (
    office_id bigint PRIMARY KEY REFERENCES billing_launch_promotion_enrollment(office_id),
    quote_id uuid NOT NULL UNIQUE,
    seat_revision bigint NOT NULL,
    grant_id bigint NOT NULL UNIQUE,
    subscription_id bigint NOT NULL,
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL,
    activated_at timestamptz NOT NULL,
    FOREIGN KEY (quote_id, office_id) REFERENCES billing_flat_rate_quote(id, office_id),
    FOREIGN KEY (office_id, seat_revision) REFERENCES billing_office_seat_term(office_id, revision),
    FOREIGN KEY (grant_id, office_id, subscription_id)
        REFERENCES promotion_grant(id, office_id, subscription_id),
    CHECK (ends_at > starts_at AND activated_at = starts_at)
);

CREATE FUNCTION billing_guard_launch_trial_entitlement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch trial entitlement is immutable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    IF EXISTS (
        SELECT FROM billing_invoice i
         WHERE i.invoice_kind = 'SUBSCRIPTION'
           AND (i.office_id = NEW.office_id OR i.subscription_id = NEW.subscription_id)
    ) OR NOT EXISTS (
        SELECT FROM billing_launch_promotion_enrollment e
          JOIN billing_flat_rate_quote q ON q.id = NEW.quote_id AND q.office_id = e.office_id
          JOIN billing_flat_rate_price_version p ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
          JOIN billing_office_seat_term t ON t.office_id = e.office_id AND t.revision = NEW.seat_revision
          JOIN promotion_grant g ON g.id = NEW.grant_id AND g.office_id = e.office_id
          JOIN promotion_campaign c ON c.id = g.campaign_id
          JOIN subscription s ON s.id = g.subscription_id AND s.office_id = e.office_id
          JOIN office o ON o.id = e.office_id
          JOIN office_registration r ON r.resulting_office_id = e.office_id
          JOIN office_membership m ON m.id = q.quoted_by_membership_id AND m.office_id = e.office_id
          JOIN app_user u ON u.id = m.user_id
         WHERE e.office_id = NEW.office_id AND e.status = 'ACTIVATED' AND e.policy_version = 'DEC_2026_V1'
           AND e.starts_at <= NEW.starts_at AND NEW.starts_at < e.ends_at AND NEW.ends_at >= e.ends_at
           AND q.accepted_at <= NEW.activated_at AND q.total_amount_won = p.displayed_monthly_amount_won
           AND p.vat_included AND t.plan_code = p.plan_code AND t.member_limit = p.member_limit
           AND t.monthly_amount_won = p.displayed_monthly_amount_won
           AND (t.terms_code, t.terms_version, t.terms_content_hash)
               = (p.terms_code, p.terms_version, p.terms_content_hash)
           AND t.expires_at IS NULL
           AND t.agreement_reference = 'LAUNCH_TRIAL_QUOTE:' || q.id::text
           AND c.code = 'LAUNCH_DEC_2026_' || e.offer AND c.status = 'ACTIVE' AND NOT c.self_redeemable
           AND c.free_months = CASE WHEN e.offer = 'INTERVIEW' THEN 6 ELSE 3 END
           AND g.status = 'ACTIVE' AND g.starts_at = NEW.starts_at AND g.free_ends_at = NEW.ends_at
           AND g.redeemed_by_membership_id = q.quoted_by_membership_id
           AND s.id = NEW.subscription_id AND s.status = 'TRIAL' AND s.trial_ends_at = NEW.ends_at
           AND s.promotion_campaign_id = c.id
           AND o.closed_at IS NULL AND r.status = 'APPROVED'
           AND (r.registration_authority, r.real_estate_license_number, r.reviewed_at)
               = (e.registration_authority, e.real_estate_license_number, e.joined_at)
           AND (o.registration_authority, o.real_estate_license_number)
               = (e.registration_authority, e.real_estate_license_number)
           AND m.role = 'OWNER' AND m.status = 'APPROVED' AND u.account_status = 'ACTIVE'
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch trial entitlement does not match its approved records';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_launch_trial_entitlement
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_trial_entitlement
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_trial_entitlement();

CREATE FUNCTION billing_extend_launch_trial_after_special_approval() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    binding billing_launch_trial_entitlement%ROWTYPE;
    trial promotion_grant%ROWTYPE;
    current_subscription subscription%ROWTYPE;
    at_time timestamptz := clock_timestamp();
BEGIN
    SELECT * INTO binding FROM billing_launch_trial_entitlement WHERE office_id = NEW.office_id;
    IF NOT FOUND OR NEW.ends_at <= at_time THEN
        RETURN NEW;
    END IF;
    -- Match promotion and subscription jobs' lock order; fulfillment locks the enrollment first.
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:subscription:' || binding.subscription_id, 0));
    SELECT * INTO trial FROM promotion_grant WHERE id = binding.grant_id FOR UPDATE;
    SELECT * INTO current_subscription FROM subscription WHERE id = binding.subscription_id FOR UPDATE;
    IF NEW.ends_at <= trial.free_ends_at OR trial.status IN ('CANCELLED', 'REVOKED', 'ENDED')
       OR NOT EXISTS (SELECT FROM office WHERE id = NEW.office_id AND closed_at IS NULL) THEN
        RETURN NEW;
    END IF;
    IF NOT ((trial.status IN ('ACTIVE', 'RECONCILIATION_REQUIRED') AND current_subscription.status = 'TRIAL')
        OR (trial.status = 'SUSPENDED' AND current_subscription.status = 'SUSPENDED')
        OR (trial.status = 'CONVERSION_PENDING' AND current_subscription.status = 'PRE_PAYMENT'))
       OR EXISTS (SELECT FROM billing_invoice WHERE subscription_id = binding.subscription_id) THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch trial extension requires reconciliation';
    END IF;
    UPDATE promotion_grant
       SET free_ends_at = NEW.ends_at, version = version + 1,
           status = CASE WHEN trial.status = 'CONVERSION_PENDING' THEN 'ACTIVE' ELSE trial.status END,
           ended_at = CASE WHEN trial.status = 'CONVERSION_PENDING' THEN NULL ELSE trial.ended_at END
     WHERE id = binding.grant_id;
    UPDATE subscription
       SET trial_ends_at = NEW.ends_at, first_billing_scheduled_at = NEW.ends_at,
           status = CASE WHEN trial.status = 'CONVERSION_PENDING' THEN 'TRIAL' ELSE current_subscription.status END,
           pre_payment_since = CASE WHEN trial.status = 'CONVERSION_PENDING' THEN NULL
                                    ELSE current_subscription.pre_payment_since END,
           updated_at = at_time, version = version + 1
     WHERE id = binding.subscription_id;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_extend_launch_trial_after_special_approval
AFTER UPDATE ON billing_launch_promotion_enrollment
FOR EACH ROW WHEN (OLD.offer IS DISTINCT FROM NEW.offer AND OLD.ends_at < NEW.ends_at)
EXECUTE FUNCTION billing_extend_launch_trial_after_special_approval();

CREATE FUNCTION billing_require_launch_trial_grant_entitlement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT FROM promotion_campaign c WHERE c.id = NEW.campaign_id
           AND c.code IN ('LAUNCH_DEC_2026_GENERAL', 'LAUNCH_DEC_2026_OUTREACH', 'LAUNCH_DEC_2026_INTERVIEW')
    ) AND NOT EXISTS (
        SELECT FROM billing_launch_trial_entitlement e WHERE e.grant_id = NEW.id
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch campaign grant requires the approved entitlement';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER billing_require_launch_trial_grant_entitlement
AFTER INSERT ON promotion_grant DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION billing_require_launch_trial_grant_entitlement();

CREATE FUNCTION billing_block_replacement_launch_trial_grant() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    IF EXISTS (SELECT FROM billing_launch_trial_entitlement e WHERE e.office_id = NEW.office_id) THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch trial grant cannot be replaced';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_block_replacement_launch_trial_grant
BEFORE INSERT ON promotion_grant
FOR EACH ROW EXECUTE FUNCTION billing_block_replacement_launch_trial_grant();

CREATE FUNCTION billing_block_legacy_invoice_for_launch_trial() RETURNS trigger LANGUAGE plpgsql AS $$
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
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch trial requires a separate paid transition';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_block_legacy_invoice_for_launch_trial
BEFORE INSERT OR UPDATE OF invoice_kind, office_id, subscription_id ON billing_invoice
FOR EACH ROW EXECUTE FUNCTION billing_block_legacy_invoice_for_launch_trial();

COMMENT ON TABLE billing_launch_trial_entitlement IS 'Immutable fulfillment of the verified launch trial. It is not a paid contract, a purchase consent, or permission to issue an invoice.';
COMMENT ON COLUMN billing_launch_trial_entitlement.starts_at IS 'Actual entitlement start; the enrollment preserves the planned start and policy end.';
COMMENT ON COLUMN billing_launch_trial_entitlement.ends_at IS 'Exclusive end; the reserved quote does not authorize charge at expiry.';
