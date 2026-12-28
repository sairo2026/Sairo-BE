-- V130 schema reversal drill for the disposable smoke database only.
-- Never erase pending invitations, review history or admitted offices.
-- This does not modify Flyway history or authorize a production downgrade.
BEGIN;
SET LOCAL lock_timeout = '3s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V130 reversal requires the isolated smoke database';
    END IF;
END $$;
LOCK TABLE public.office, public.internal_test_office_application IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.office WHERE internal_test_id IS NOT NULL)
       OR EXISTS (SELECT FROM public.internal_test_office_application) THEN
        RAISE EXCEPTION 'V130 admission data exists, preserve the schema';
    END IF;
END $$;

ALTER FUNCTION public.billing_internal_test_office(bigint) SECURITY INVOKER RESET search_path;
DROP TRIGGER sairo_guard_isolated_test_office_classification ON public.billing_internal_test_office_event;
DROP FUNCTION public.sairo_guard_isolated_test_billing_event();
DROP TRIGGER sairo_guard_internal_test_office_membership ON public.office_membership;
DROP FUNCTION public.sairo_guard_internal_test_office_membership();
DROP TABLE public.internal_test_office_application;
DROP TRIGGER sairo_guard_internal_test_office_identity ON public.office;
DROP FUNCTION public.sairo_guard_internal_test_office_identity();
ALTER TABLE public.office
    DROP CONSTRAINT ck_office_internal_test_identity,
    DROP COLUMN internal_test_id,
    ALTER COLUMN registration_authority SET NOT NULL,
    ALTER COLUMN real_estate_license_number SET NOT NULL,
    ALTER COLUMN business_registration_number SET NOT NULL,
    ALTER COLUMN representative_name SET NOT NULL,
    ALTER COLUMN representative_phone SET NOT NULL,
    ALTER COLUMN address SET NOT NULL;
COMMIT;
