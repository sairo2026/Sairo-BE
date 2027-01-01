-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V152 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.office_customer_intake_default, public.quick_record, public.customer_inquiry, public.customer_inquiry_event, public.customer_contact_hours IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.office_customer_intake_default)
        OR EXISTS (SELECT FROM public.quick_record)
        OR EXISTS (SELECT FROM public.customer_inquiry)
        OR EXISTS (SELECT FROM public.customer_inquiry_event)
        OR EXISTS (SELECT FROM public.customer_contact_hours) THEN
        RAISE EXCEPTION 'V152 records exist, preserve the schema';
    END IF;
END $$;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.property p JOIN public.property_category c ON c.id = p.category_id
               WHERE c.office_id IS NULL AND c.code = 'UNCLASSIFIED') THEN
        RAISE EXCEPTION 'V152 unclassified properties exist, preserve the schema';
    END IF;
END $$;
DELETE FROM public.property_category WHERE office_id IS NULL AND code = 'UNCLASSIFIED';
DROP TABLE public.office_customer_intake_default, public.quick_record, public.customer_inquiry, public.customer_inquiry_event, public.customer_contact_hours;
COMMIT;
