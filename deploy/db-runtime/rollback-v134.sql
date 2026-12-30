-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V134 reversal requires the isolated smoke database';
    END IF;
END $$;

DROP INDEX public.ix_customer_demand_region_condition;
DROP INDEX public.ix_property_office_listed_updated;
DROP TRIGGER customer_demand_condition_office ON public.customer_demand_condition;
DROP FUNCTION public.sairo_set_demand_condition_office();
ALTER TABLE public.customer_demand_condition DROP COLUMN office_id;
COMMIT;
