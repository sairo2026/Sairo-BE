BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V161 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.office IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.office WHERE business_contact_phone IS NOT NULL) THEN
        RAISE EXCEPTION 'V161 business contact data exists, preserve the schema';
    END IF;
END $$;

DROP INDEX IF EXISTS public.ix_task_related_property;
DROP INDEX IF EXISTS public.ix_visit_contact_record_office_property;
DROP INDEX IF EXISTS public.ix_contract_property;
DROP INDEX IF EXISTS public.ix_customer_property_interest_property;
DROP INDEX IF EXISTS public.ix_property_access_approval_property;
DROP INDEX IF EXISTS public.ix_visit_property_apply_grant_property;
ALTER TABLE public.office DROP COLUMN business_contact_phone;
COMMIT;
