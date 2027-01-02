\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.staff_visit_coordination.v187', 0));

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE success
            AND script = 'V187__add_staff_visit_coordination_and_direct_record.sql') THEN
        RAISE EXCEPTION 'V187 requires its migration';
    END IF;
    IF EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.uq_visit_contact_record_request')
          AND pg_get_indexdef(i.indexrelid) <> 'CREATE UNIQUE INDEX uq_visit_contact_record_request ON public.visit_contact_record USING btree (visit_request_id) WHERE (visit_request_id IS NOT NULL)') THEN
        RAISE EXCEPTION 'V187 index has an unexpected definition';
    END IF;
END $$;

SELECT 'DROP INDEX CONCURRENTLY public.uq_visit_contact_record_request'
FROM pg_index i
WHERE i.indexrelid = to_regclass('public.uq_visit_contact_record_request') AND NOT i.indisvalid
\gexec

CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS uq_visit_contact_record_request ON public.visit_contact_record (visit_request_id) WHERE visit_request_id IS NOT NULL;

ALTER TABLE public.visit_coordination VALIDATE CONSTRAINT ck_visit_coordination_deferred_customer;
ALTER TABLE public.visit_coordination VALIDATE CONSTRAINT ck_visit_coordination_record_origin;
ALTER TABLE public.visit_candidate_property VALIDATE CONSTRAINT visit_candidate_property_skip_check;
ALTER TABLE public.visit_contact_record VALIDATE CONSTRAINT visit_contact_record_visit_request_id_fkey;
ALTER TABLE public.visit_contact_record VALIDATE CONSTRAINT visit_contact_record_customer_consent_check;
ALTER TABLE public.visit_contact_record VALIDATE CONSTRAINT visit_contact_record_confirmed_consent_check;

SELECT pg_advisory_unlock(hashtextextended('sairo.staff_visit_coordination.v187', 0));
