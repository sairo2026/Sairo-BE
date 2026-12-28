-- Reversal drill only. Do not downgrade an application while unlinked visits exist.
-- Does not modify Flyway history or customer data.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V131 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.visit_coordination, public.visit_customer_link IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.visit_coordination WHERE customer_id IS NULL) THEN
        RAISE EXCEPTION 'V131 unlinked visit data exists, preserve the schema';
    END IF;
END $$;

DROP TRIGGER sairo_require_visit_link_customer ON public.visit_customer_link;
DROP FUNCTION public.sairo_require_visit_link_customer();
DROP TRIGGER sairo_guard_visit_customer_attachment ON public.visit_coordination;
DROP FUNCTION public.sairo_guard_visit_customer_attachment();
ALTER TABLE public.visit_coordination
    ALTER COLUMN customer_id SET NOT NULL,
    DROP CONSTRAINT ck_visit_coordination_deferred_customer;
COMMIT;
