SET LOCAL lock_timeout = '3s';

ALTER TABLE public.office
    ADD COLUMN internal_test_id uuid UNIQUE,
    ALTER COLUMN registration_authority DROP NOT NULL,
    ALTER COLUMN real_estate_license_number DROP NOT NULL,
    ALTER COLUMN business_registration_number DROP NOT NULL,
    ALTER COLUMN representative_name DROP NOT NULL,
    ALTER COLUMN representative_phone DROP NOT NULL,
    ALTER COLUMN address DROP NOT NULL,
    ADD CONSTRAINT ck_office_internal_test_identity CHECK (
        (internal_test_id IS NULL AND registration_authority IS NOT NULL
            AND real_estate_license_number IS NOT NULL AND business_registration_number IS NOT NULL
            AND representative_name IS NOT NULL AND representative_phone IS NOT NULL AND address IS NOT NULL)
        OR
        (internal_test_id IS NOT NULL AND registration_authority IS NULL
            AND real_estate_license_number IS NULL AND business_registration_number IS NULL
            AND representative_name IS NULL AND representative_phone IS NULL AND address IS NULL)
    ) NOT VALID;

ALTER TABLE public.office VALIDATE CONSTRAINT ck_office_internal_test_identity;

CREATE FUNCTION public.sairo_guard_internal_test_office_identity() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.internal_test_id IS DISTINCT FROM NEW.internal_test_id THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'office test identity is immutable';
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_guard_internal_test_office_identity() FROM PUBLIC;

CREATE TRIGGER sairo_guard_internal_test_office_identity
    BEFORE UPDATE OF internal_test_id ON public.office
    FOR EACH ROW EXECUTE FUNCTION public.sairo_guard_internal_test_office_identity();

CREATE TABLE public.internal_test_office_application (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    applicant_user_id bigint NOT NULL UNIQUE REFERENCES public.app_user(id),
    staff_user_id bigint UNIQUE REFERENCES public.app_user(id),
    office_name varchar(100) NOT NULL CHECK (length(btrim(office_name)) BETWEEN 1 AND 100),
    invited_by_operator_id bigint NOT NULL REFERENCES public.operator_account(id),
    invited_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > invited_at),
    submitted_at timestamptz,
    reviewed_at timestamptz,
    reviewed_by_operator_id bigint REFERENCES public.operator_account(id),
    decision varchar(10) CHECK (decision IN ('APPROVED','REJECTED')),
    office_id bigint UNIQUE REFERENCES public.office(id),
    CHECK (staff_user_id IS NULL OR applicant_user_id <> staff_user_id),
    CHECK (submitted_at IS NULL OR (submitted_at >= invited_at AND submitted_at < expires_at)),
    CHECK (
        (decision IS NULL AND reviewed_at IS NULL AND reviewed_by_operator_id IS NULL AND office_id IS NULL)
        OR (decision IS NOT NULL AND submitted_at IS NOT NULL AND reviewed_at IS NOT NULL
            AND reviewed_at >= submitted_at AND reviewed_by_operator_id IS NOT NULL
            AND ((decision = 'APPROVED') = (office_id IS NOT NULL)))
    )
);

CREATE FUNCTION public.sairo_guard_internal_test_office_membership() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM public.office WHERE id = NEW.office_id AND internal_test_id IS NOT NULL)
       AND NOT EXISTS (
            SELECT 1 FROM public.internal_test_office_application a
             WHERE a.office_id = NEW.office_id AND a.decision = 'APPROVED'
               AND (
                 (NEW.user_id = a.applicant_user_id AND NEW.role = 'OWNER'
                    AND NEW.request_source = 'REGISTRATION')
                 OR (NEW.user_id = a.staff_user_id AND NEW.role = 'AGENT'
                    AND NEW.request_source = 'INVITE'
                    AND (NEW.status <> 'APPROVED' OR NEW.invitation_accepted_at IS NOT NULL)))
               AND NEW.qualification_number IS NULL
               AND NEW.employment_report_confirmed IS NULL AND NEW.training_confirmed IS NULL
               AND (NEW.legal_identity IS NULL OR NEW.legal_identity = 'UNCONFIRMED')
       ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'invalid internal test office membership';
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_guard_internal_test_office_membership() FROM PUBLIC;

CREATE TRIGGER sairo_guard_internal_test_office_membership
    BEFORE INSERT OR UPDATE OF office_id, user_id, role, request_source, status, invitation_accepted_at,
        qualification_number, employment_report_confirmed, training_confirmed, legal_identity
    ON public.office_membership FOR EACH ROW
    EXECUTE FUNCTION public.sairo_guard_internal_test_office_membership();

COMMENT ON COLUMN public.office.internal_test_id IS
    'Private, immutable UUID for an internally admitted synthetic office. Never a registration number.';
COMMENT ON TABLE public.internal_test_office_application IS
    'One-use, account-bound internal test admission and separately reviewed result. No customer identity or evidence.';

ALTER FUNCTION public.billing_internal_test_office(bigint)
    SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp;

CREATE FUNCTION public.sairo_guard_isolated_test_billing_event() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM public.office WHERE id = NEW.office_id AND internal_test_id IS NOT NULL)
        AND NEW.action = 'RELEASE' THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'internal test office classification is permanent';
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_guard_isolated_test_billing_event() FROM PUBLIC;

CREATE TRIGGER sairo_guard_isolated_test_office_classification
    BEFORE INSERT ON public.billing_internal_test_office_event
    FOR EACH ROW EXECUTE FUNCTION public.sairo_guard_isolated_test_billing_event();

REVOKE ALL ON TABLE public.internal_test_office_application FROM PUBLIC;
REVOKE ALL ON SEQUENCE public.internal_test_office_application_id_seq FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sairo_member_runtime') THEN
        GRANT SELECT ON public.internal_test_office_application TO sairo_member_runtime;
        GRANT UPDATE (submitted_at) ON public.internal_test_office_application TO sairo_member_runtime;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sairo_operator_runtime') THEN
        GRANT SELECT, INSERT ON public.internal_test_office_application TO sairo_operator_runtime;
        GRANT UPDATE (reviewed_at, reviewed_by_operator_id, decision, office_id)
            ON public.internal_test_office_application TO sairo_operator_runtime;
        GRANT USAGE ON SEQUENCE public.internal_test_office_application_id_seq TO sairo_operator_runtime;
    END IF;
END;
$$;
