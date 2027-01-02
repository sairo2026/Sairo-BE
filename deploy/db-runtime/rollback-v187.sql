BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V187 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.visit_coordination, public.visit_candidate_property, public.visit_contact_record,
    public.visit_customer_link, public.visit_staff_availability, public.visit_staff_availability_slot,
    public.visit_coordination_companion, public.visit_coordination_staff_event IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.visit_coordination WHERE record_origin IS NOT NULL)
       OR EXISTS (SELECT FROM public.visit_candidate_property WHERE skipped_at IS NOT NULL)
       OR EXISTS (SELECT FROM public.visit_contact_record
                  WHERE visit_request_id IS NOT NULL OR customer_consent_method IS NOT NULL
                     OR overridden_rules IS NOT NULL)
       OR EXISTS (SELECT FROM public.visit_customer_link WHERE response_key_hash IS NOT NULL)
       OR EXISTS (SELECT FROM public.visit_staff_availability)
       OR EXISTS (SELECT FROM public.visit_coordination_companion)
       OR EXISTS (SELECT FROM public.visit_coordination_staff_event) THEN
        RAISE EXCEPTION 'V187 staff visit records exist, preserve the schema';
    END IF;
END $$;

DROP TABLE public.visit_staff_availability_slot, public.visit_staff_availability,
    public.visit_coordination_companion, public.visit_coordination_staff_event;
DROP TRIGGER sairo_guard_visit_record_origin ON public.visit_coordination;
DROP FUNCTION public.sairo_guard_visit_record_origin();
CREATE OR REPLACE FUNCTION public.sairo_guard_visit_customer_attachment() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF OLD.customer_id IS NOT NULL OR OLD.status <> 'TIME_COLLECTING' THEN
        RAISE EXCEPTION 'visit customer cannot be replaced' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
ALTER TABLE public.visit_coordination
    DROP CONSTRAINT ck_visit_coordination_record_origin,
    DROP CONSTRAINT ck_visit_coordination_deferred_customer,
    ADD CONSTRAINT ck_visit_coordination_deferred_customer
        CHECK (customer_id IS NOT NULL OR status IN ('TIME_COLLECTING', 'CANCELLED')),
    DROP COLUMN record_origin;
DROP INDEX IF EXISTS public.uq_visit_contact_record_request;
ALTER TABLE public.visit_contact_record
    DROP CONSTRAINT visit_contact_record_confirmed_consent_check,
    DROP CONSTRAINT visit_contact_record_customer_consent_check,
    DROP CONSTRAINT visit_contact_record_visit_request_id_fkey,
    DROP COLUMN visit_request_id,
    DROP COLUMN customer_consent_method,
    DROP COLUMN customer_consented_at,
    DROP COLUMN overridden_rules;
ALTER TABLE public.visit_candidate_property
    DROP CONSTRAINT visit_candidate_property_skip_check,
    DROP COLUMN skipped_at,
    DROP COLUMN skip_reason_code;
ALTER TABLE public.visit_customer_link DROP COLUMN response_key_hash;
COMMIT;
