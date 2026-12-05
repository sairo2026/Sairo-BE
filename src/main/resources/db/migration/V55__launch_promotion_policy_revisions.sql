CREATE TABLE billing_launch_promotion_policy_revision (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    action text NOT NULL CHECK (action IN ('SCHEDULE', 'PAUSE', 'RESUME', 'END', 'EXTEND')),
    effective_at timestamptz NOT NULL,
    joined_from date NOT NULL,
    joined_through date NOT NULL,
    free_months integer NOT NULL CHECK (free_months BETWEEN 1 AND 120),
    evidence_reference varchar(200) NOT NULL
        CHECK (length(btrim(evidence_reference)) BETWEEN 1 AND 200),
    proposed_by_operator_id bigint REFERENCES operator_account(id),
    proposed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    approved_by_operator_id bigint REFERENCES operator_account(id),
    approved_at timestamptz,
    CHECK (joined_through >= joined_from),
    CHECK ((approved_at IS NULL) = (approved_by_operator_id IS NULL)
        OR (id = 1 AND proposed_by_operator_id IS NULL AND approved_by_operator_id IS NULL)),
    CHECK (approved_by_operator_id IS NULL OR approved_by_operator_id <> proposed_by_operator_id)
);

CREATE UNIQUE INDEX uq_approved_launch_policy_effective_at
    ON billing_launch_promotion_policy_revision (effective_at) WHERE approved_at IS NOT NULL;

-- The initial approved revision preserves the inclusive KST join window and three calendar months.
INSERT INTO billing_launch_promotion_policy_revision
    (action, effective_at, joined_from, joined_through, free_months,
    evidence_reference, proposed_at, approved_at)
VALUES ('SCHEDULE', '2026-12-06 15:00:00+00', '2026-12-07', '2027-03-31', 3,
        'INITIAL_RELEASE_POLICY', transaction_timestamp(), transaction_timestamp());

CREATE FUNCTION billing_guard_launch_promotion_policy_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.proposed_by_operator_id IS NULL OR NEW.approved_at IS NOT NULL
           OR NEW.approved_by_operator_id IS NOT NULL THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'policy revision requires an operator proposal';
        END IF;
        NEW.proposed_at := clock_timestamp();
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.approved_at IS NOT NULL OR NEW.approved_by_operator_id IS NULL
           OR NEW.approved_by_operator_id = OLD.proposed_by_operator_id
           OR (to_jsonb(NEW) - ARRAY['approved_by_operator_id', 'approved_at'])
              <> (to_jsonb(OLD) - ARRAY['approved_by_operator_id', 'approved_at']) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'only independent policy approval is allowed';
        END IF;
        NEW.approved_at := clock_timestamp();
    ELSE
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'policy revisions are durable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_launch_promotion_policy_revision
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_promotion_policy_revision
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_promotion_policy_revision();

ALTER TABLE billing_launch_promotion_enrollment
    ADD COLUMN policy_revision_id bigint REFERENCES billing_launch_promotion_policy_revision(id),
    ADD COLUMN free_months integer;

ALTER TABLE billing_launch_promotion_enrollment DISABLE TRIGGER USER;

UPDATE billing_launch_promotion_enrollment
   SET free_months = CASE offer WHEN 'INTERVIEW' THEN 6 WHEN 'NONE' THEN 0 ELSE 3 END;

ALTER TABLE billing_launch_promotion_enrollment ENABLE TRIGGER USER;

ALTER TABLE billing_launch_promotion_enrollment
    ALTER COLUMN free_months SET NOT NULL,
    ADD CONSTRAINT ck_launch_enrollment_free_months CHECK (
        (offer = 'NONE' AND free_months = 0)
        OR (offer = 'INTERVIEW' AND free_months = 6)
        OR (offer = 'OUTREACH' AND free_months = 3)
        OR (offer = 'GENERAL' AND free_months BETWEEN 1 AND 120));

CREATE OR REPLACE FUNCTION billing_guard_launch_promotion_enrollment() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    approved_offer text;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch promotion enrollment is durable';
    END IF;
    IF NOT EXISTS (
        SELECT FROM office_registration r WHERE r.resulting_office_id = NEW.office_id
          AND r.status = 'APPROVED' AND r.reviewed_at = NEW.joined_at
          AND r.registration_authority = NEW.registration_authority
          AND r.real_estate_license_number = NEW.real_estate_license_number
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch promotion requires verified office identity';
    END IF;
    IF TG_OP = 'INSERT' THEN
        PERFORM pg_advisory_xact_lock(hashtextextended(
            jsonb_build_array('launch-promotion', NEW.policy_version, NEW.registration_authority,
                              NEW.real_estate_license_number)::text, 0));
        IF NEW.status = 'ACTIVATED' THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch promotion enrollment must be recorded first';
        END IF;
        IF NEW.offer IN ('INTERVIEW', 'OUTREACH') AND NOT EXISTS (
            SELECT FROM billing_launch_promotion_target t WHERE t.policy_version = NEW.policy_version
              AND t.registration_authority = NEW.registration_authority
              AND t.real_estate_license_number = NEW.real_estate_license_number
              AND t.offer = NEW.offer AND t.approved_at <= clock_timestamp()
        ) THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'special launch promotion target must be approved';
        END IF;
        SELECT t.offer INTO approved_offer FROM billing_launch_promotion_target t
         WHERE (t.policy_version, t.registration_authority, t.real_estate_license_number) =
               (NEW.policy_version, NEW.registration_authority, NEW.real_estate_license_number)
           AND t.approved_at IS NOT NULL
         ORDER BY t.offer = 'INTERVIEW' DESC
         LIMIT 1;
        IF approved_offer IS NOT NULL
           AND (NEW.offer <> 'GENERAL' OR NEW.free_months <=
                CASE WHEN approved_offer = 'INTERVIEW' THEN 6 ELSE 3 END) THEN
            NEW.offer := approved_offer;
            NEW.reason := 'APPROVED_' || approved_offer;
            NEW.status := 'PENDING';
        END IF;
        NEW.initial_offer := NEW.offer;
    ELSIF NEW.offer <> OLD.offer THEN
        IF NOT (
            ((NEW.offer = 'INTERVIEW' AND OLD.offer <> 'INTERVIEW')
              OR (NEW.offer = 'OUTREACH' AND OLD.offer IN ('NONE', 'GENERAL')))
            AND OLD.free_months <= CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END
            AND EXISTS (
                SELECT FROM billing_launch_promotion_target t
                 WHERE (t.policy_version, t.registration_authority, t.real_estate_license_number, t.offer) =
                       (OLD.policy_version, OLD.registration_authority, OLD.real_estate_license_number, NEW.offer)
                   AND t.approved_at IS NOT NULL
            )
            AND (to_jsonb(NEW) - ARRAY['offer', 'reason', 'status', 'ends_at', 'target_offer']) =
                (to_jsonb(OLD) - ARRAY['offer', 'reason', 'status', 'ends_at', 'target_offer'])
            AND ((OLD.status <> 'ACTIVATED' AND NEW.status = 'PENDING' AND NEW.ends_at IS NULL)
              OR (OLD.status = 'ACTIVATED' AND NEW.status = 'ACTIVATED' AND NEW.ends_at =
                  greatest(OLD.ends_at, (((OLD.starts_at AT TIME ZONE 'Asia/Seoul') +
                      CASE WHEN NEW.offer = 'INTERVIEW' THEN interval '6 months' ELSE interval '3 months' END)
                      AT TIME ZONE 'Asia/Seoul'))))
        ) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch promotion target improvement is not valid';
        END IF;
    ELSIF OLD.status <> 'PENDING' OR NEW.status <> 'ACTIVATED'
          OR (OLD.verified_legacy_ends_at IS NOT NULL AND (NEW.verified_legacy_ends_at IS NULL
              OR NEW.verified_legacy_ends_at < OLD.verified_legacy_ends_at))
          OR ROW(NEW.office_id, NEW.registration_authority, NEW.real_estate_license_number,
                 NEW.policy_version, NEW.offer, NEW.initial_offer, NEW.reason, NEW.joined_at, NEW.recorded_at)
             IS DISTINCT FROM ROW(OLD.office_id, OLD.registration_authority, OLD.real_estate_license_number,
                                  OLD.policy_version, OLD.offer, OLD.initial_offer, OLD.reason, OLD.joined_at, OLD.recorded_at) THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'only initial launch promotion activation is allowed';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION billing_apply_approved_launch_promotion_target() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE billing_launch_promotion_enrollment e
       SET offer = NEW.offer,
           reason = 'APPROVED_' || NEW.offer,
           status = CASE WHEN e.status = 'ACTIVATED' THEN 'ACTIVATED' ELSE 'PENDING' END,
           ends_at = CASE WHEN e.status = 'ACTIVATED' THEN
               greatest(e.ends_at, (((e.starts_at AT TIME ZONE 'Asia/Seoul') +
                   CASE WHEN NEW.offer = 'INTERVIEW' THEN interval '6 months' ELSE interval '3 months' END)
                   AT TIME ZONE 'Asia/Seoul')) END
     WHERE (e.policy_version, e.registration_authority, e.real_estate_license_number) =
           (NEW.policy_version, NEW.registration_authority, NEW.real_estate_license_number)
       AND e.free_months <= CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END
       AND ((NEW.offer = 'INTERVIEW' AND e.offer <> 'INTERVIEW')
         OR (NEW.offer = 'OUTREACH' AND e.offer IN ('NONE', 'GENERAL')));
    RETURN NEW;
END;
$$;

CREATE FUNCTION billing_guard_launch_enrollment_policy_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    selected_revision bigint;
    selected_months integer;
BEGIN
    IF TG_OP = 'INSERT' THEN
        PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-policy', 0));
        IF NEW.offer IN ('INTERVIEW', 'OUTREACH') THEN
            NEW.free_months := CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END;
        ELSIF NEW.offer = 'GENERAL' THEN
            SELECT p.id, p.free_months INTO selected_revision, selected_months
              FROM billing_launch_promotion_policy_revision p
             WHERE p.approved_at IS NOT NULL
               AND CASE WHEN p.proposed_by_operator_id IS NULL THEN p.effective_at ELSE greatest(p.effective_at, p.approved_at) END <= NEW.joined_at
             ORDER BY CASE WHEN p.proposed_by_operator_id IS NULL THEN p.effective_at ELSE greatest(p.effective_at, p.approved_at) END DESC, p.id DESC LIMIT 1;
            IF selected_revision IS NULL OR NEW.policy_revision_id IS DISTINCT FROM selected_revision
               OR NEW.free_months <> selected_months OR NOT EXISTS (
                   SELECT FROM billing_launch_promotion_policy_revision p WHERE p.id = selected_revision
                     AND p.action IN ('SCHEDULE', 'RESUME', 'EXTEND')
                     AND (NEW.joined_at AT TIME ZONE 'Asia/Seoul')::date
                         BETWEEN p.joined_from AND p.joined_through) THEN
                RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'general enrollment requires an approved effective policy';
            END IF;
        ELSIF NEW.free_months <> 0 THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'ineligible enrollment cannot have free months';
        END IF;
    ELSIF TG_OP = 'UPDATE' THEN
        IF NEW.policy_revision_id IS DISTINCT FROM OLD.policy_revision_id
           OR (NEW.offer = OLD.offer AND NEW.free_months <> OLD.free_months)
           OR (NEW.offer <> OLD.offer AND NEW.free_months <> OLD.free_months
               AND NEW.free_months <> CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'enrollment policy snapshot is immutable';
        END IF;
        IF NEW.offer <> OLD.offer THEN
            NEW.free_months := CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END;
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER zz_billing_guard_launch_enrollment_policy_snapshot
BEFORE INSERT OR UPDATE ON billing_launch_promotion_enrollment
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_enrollment_policy_snapshot();

CREATE OR REPLACE FUNCTION billing_guard_launch_trial_entitlement() RETURNS trigger LANGUAGE plpgsql AS $$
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
           AND e.free_months BETWEEN 1 AND 120
           AND e.starts_at <= NEW.starts_at AND NEW.starts_at < e.ends_at AND NEW.ends_at >= e.ends_at
           AND q.accepted_at <= NEW.activated_at AND q.total_amount_won = p.displayed_monthly_amount_won
           AND p.vat_included AND t.plan_code = p.plan_code AND t.member_limit = p.member_limit
           AND t.monthly_amount_won = p.displayed_monthly_amount_won
           AND (t.terms_code, t.terms_version, t.terms_content_hash)
               = (p.terms_code, p.terms_version, p.terms_content_hash)
           AND t.expires_at IS NULL
           AND t.agreement_reference = 'LAUNCH_TRIAL_QUOTE:' || q.id::text
           AND c.code = 'LAUNCH_DEC_2026_' || e.offer AND c.status = 'ACTIVE' AND NOT c.self_redeemable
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

COMMENT ON TABLE billing_launch_promotion_policy_revision IS 'Immutable approved policy actions; only effective approved revisions govern new general eligibility.';
COMMENT ON COLUMN billing_launch_promotion_enrollment.policy_revision_id IS 'Policy revision selected at the first eligibility decision; null for legacy and special-only decisions.';
COMMENT ON COLUMN billing_launch_promotion_enrollment.free_months IS 'First decision duration snapshot; later policy actions do not revise it.';
