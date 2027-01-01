\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '10min';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V169 reversal requires the isolated database';
    END IF;
END $$;
DROP INDEX CONCURRENTLY IF EXISTS public.ix_visit_schedule_item_office_start_active;
DROP INDEX CONCURRENTLY IF EXISTS public.ix_property_owner_occupant_current_cover;
DROP INDEX CONCURRENTLY IF EXISTS public.ix_property_offer_active_cover;
DROP INDEX CONCURRENTLY IF EXISTS public.ix_visit_coordination_visit_cover;
DROP INDEX CONCURRENTLY IF EXISTS public.ix_visit_candidate_property_visit_cover;
DROP INDEX CONCURRENTLY IF EXISTS public.ix_task_related_property;
