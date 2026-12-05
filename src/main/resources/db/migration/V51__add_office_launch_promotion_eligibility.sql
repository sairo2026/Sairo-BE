CREATE TABLE billing_launch_promotion_target (
    id bigint GENERATED ALWAYS AS IDENTITY UNIQUE NOT NULL,
    policy_version text NOT NULL CHECK (length(btrim(policy_version)) BETWEEN 1 AND 40),
    registration_authority varchar(100) NOT NULL CHECK (registration_authority <> '' AND registration_authority = btrim(registration_authority)),
    real_estate_license_number varchar(30) NOT NULL CHECK (real_estate_license_number <> '' AND real_estate_license_number = btrim(real_estate_license_number)),
    offer text NOT NULL CHECK (offer IN ('INTERVIEW', 'OUTREACH')),
    evidence_reference text NOT NULL CHECK (length(btrim(evidence_reference)) BETWEEN 1 AND 200),
    proposed_by_operator_id bigint NOT NULL REFERENCES operator_account(id),
    proposed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    approved_by_operator_id bigint REFERENCES operator_account(id),
    approved_at timestamptz,
    PRIMARY KEY (policy_version, registration_authority, real_estate_license_number, offer),
    CHECK ((approved_at IS NULL) = (approved_by_operator_id IS NULL)),
    CHECK (approved_at IS NULL OR (approved_at >= proposed_at AND approved_by_operator_id <> proposed_by_operator_id))
);

CREATE FUNCTION billing_guard_launch_promotion_target() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.approved_by_operator_id IS NOT NULL OR NEW.approved_at IS NOT NULL THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch promotion target must be proposed first';
        END IF;
        NEW.proposed_at := clock_timestamp();
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.approved_at IS NOT NULL OR NEW.approved_by_operator_id IS NULL
           OR (to_jsonb(NEW) - ARRAY['approved_by_operator_id', 'approved_at'])
              <> (to_jsonb(OLD) - ARRAY['approved_by_operator_id', 'approved_at']) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'only initial target approval is allowed';
        END IF;
        PERFORM pg_advisory_xact_lock(hashtextextended(
            jsonb_build_array('launch-promotion', NEW.policy_version, NEW.registration_authority,
                              NEW.real_estate_license_number)::text, 0));
        NEW.approved_at := clock_timestamp();
    ELSIF OLD.approved_at IS NOT NULL THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'approved launch promotion target is immutable';
    ELSE
        RETURN OLD;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_launch_promotion_target
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_promotion_target
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_promotion_target();

CREATE TABLE billing_launch_promotion_enrollment (
    office_id bigint PRIMARY KEY REFERENCES office_registration(resulting_office_id),
    registration_authority varchar(100) NOT NULL,
    real_estate_license_number varchar(30) NOT NULL,
    policy_version text NOT NULL CHECK (length(btrim(policy_version)) BETWEEN 1 AND 40),
    offer text NOT NULL CHECK (offer IN ('NONE', 'GENERAL', 'INTERVIEW', 'OUTREACH')),
    initial_offer text NOT NULL CHECK (initial_offer IN ('NONE', 'GENERAL', 'INTERVIEW', 'OUTREACH')),
    reason text NOT NULL,
    target_offer text GENERATED ALWAYS AS (CASE WHEN offer IN ('INTERVIEW', 'OUTREACH') THEN offer END) STORED,
    status text NOT NULL CHECK (status IN ('INELIGIBLE', 'PENDING', 'ACTIVATED')),
    joined_at timestamptz NOT NULL,
    verified_legacy_ends_at timestamptz,
    service_available_at timestamptz,
    starts_at timestamptz,
    ends_at timestamptz,
    activated_at timestamptz,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (registration_authority, real_estate_license_number),
    FOREIGN KEY (policy_version, registration_authority, real_estate_license_number, target_offer)
        REFERENCES billing_launch_promotion_target(policy_version, registration_authority, real_estate_license_number, offer),
    CHECK ((offer = 'NONE' AND reason = 'OUTSIDE_GENERAL_WINDOW')
        OR (offer = 'GENERAL' AND reason = 'GENERAL_JOIN_WINDOW')
        OR (offer = 'INTERVIEW' AND reason = 'APPROVED_INTERVIEW')
        OR (offer = 'OUTREACH' AND reason = 'APPROVED_OUTREACH')),
    CHECK ((status = 'INELIGIBLE') = (offer = 'NONE')),
    CHECK (
        (status IN ('INELIGIBLE', 'PENDING') AND service_available_at IS NULL
            AND starts_at IS NULL AND ends_at IS NULL AND activated_at IS NULL)
        OR (status = 'ACTIVATED' AND service_available_at IS NOT NULL
            AND starts_at IS NOT NULL AND ends_at IS NOT NULL AND activated_at IS NOT NULL
            AND starts_at = greatest(joined_at, service_available_at) AND ends_at > starts_at
            AND activated_at >= starts_at AND (verified_legacy_ends_at IS NULL OR ends_at >= verified_legacy_ends_at))
    )
);

CREATE FUNCTION billing_guard_launch_promotion_enrollment() RETURNS trigger LANGUAGE plpgsql AS $$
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
        IF approved_offer IS NOT NULL THEN
            NEW.offer := approved_offer;
            NEW.reason := 'APPROVED_' || approved_offer;
            NEW.status := 'PENDING';
        END IF;
        NEW.initial_offer := NEW.offer;
    ELSIF NEW.offer <> OLD.offer THEN
        IF NOT (
            ((NEW.offer = 'INTERVIEW' AND OLD.offer <> 'INTERVIEW')
              OR (NEW.offer = 'OUTREACH' AND OLD.offer IN ('NONE', 'GENERAL')))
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

CREATE TRIGGER billing_guard_launch_promotion_enrollment
BEFORE INSERT OR UPDATE OR DELETE ON billing_launch_promotion_enrollment
FOR EACH ROW EXECUTE FUNCTION billing_guard_launch_promotion_enrollment();

CREATE FUNCTION billing_apply_approved_launch_promotion_target() RETURNS trigger LANGUAGE plpgsql AS $$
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
       AND ((NEW.offer = 'INTERVIEW' AND e.offer <> 'INTERVIEW')
         OR (NEW.offer = 'OUTREACH' AND e.offer IN ('NONE', 'GENERAL')));
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_apply_approved_launch_promotion_target
AFTER UPDATE ON billing_launch_promotion_target
FOR EACH ROW EXECUTE FUNCTION billing_apply_approved_launch_promotion_target();

COMMENT ON TABLE billing_launch_promotion_target IS 'Explicitly proposed and separately approved special launch eligibility for a verified office identity.';
COMMENT ON COLUMN billing_launch_promotion_target.evidence_reference IS 'Opaque internal reference. Keep source material and contact information outside this ledger.';
COMMENT ON TABLE billing_launch_promotion_enrollment IS 'First launch eligibility decision and single activation per approved office identity.';
COMMENT ON COLUMN billing_launch_promotion_enrollment.initial_offer IS 'Immutable first offer. Each later improvement is evidenced by its independently approved target.';
COMMENT ON COLUMN billing_launch_promotion_enrollment.ends_at IS 'Exclusive promotion end, including a later verified legacy floor.';
