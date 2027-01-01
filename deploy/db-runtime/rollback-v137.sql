BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V137 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.customer_demand_condition, public.property IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.customer_demand_condition
               WHERE num_nonnulls(ended_at, end_reason, ended_by_membership_id,
                                  deleted_at, deleted_by_membership_id) > 0)
        OR EXISTS (SELECT FROM public.property
                   WHERE num_nonnulls(area_source, area_source_date, area_source_basis) > 0) THEN
        RAISE EXCEPTION 'V137 ended condition or area source data exists, preserve the schema';
    END IF;
END $$;

DROP INDEX public.ix_property_building_name_trgm;
DROP INDEX public.ix_property_offer_property_status;
DROP TRIGGER customer_demand_condition_deleted_role_relation ON public.customer_demand_condition;
DROP FUNCTION public.sairo_demand_condition_deleted_changed();
CREATE OR REPLACE FUNCTION public.sairo_sync_customer_role_relation(p_customer bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    PERFORM 1 FROM public.customer WHERE id = p_customer FOR NO KEY UPDATE;
    UPDATE public.customer c
    SET has_role_relation = r.related
    FROM (
        SELECT EXISTS (
                   SELECT FROM public.customer_demand_condition d WHERE d.customer_id = p_customer)
               OR EXISTS (
                   SELECT FROM public.property_owner_occupant o WHERE o.customer_id = p_customer)
               AS related
    ) r
    WHERE c.id = p_customer AND c.has_role_relation IS DISTINCT FROM r.related;
END;
$$;
ALTER TABLE public.customer_demand_condition
    DROP CONSTRAINT ck_customer_demand_condition_end,
    DROP COLUMN ended_at,
    DROP COLUMN end_reason,
    DROP COLUMN ended_by_membership_id,
    DROP COLUMN deleted_at,
    DROP COLUMN deleted_by_membership_id;
ALTER TABLE public.property
    DROP CONSTRAINT ck_property_area_source,
    DROP COLUMN area_source,
    DROP COLUMN area_source_date,
    DROP COLUMN area_source_basis;
COMMIT;
