\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SET plan_cache_mode = force_custom_plan;
SELECT pg_advisory_lock(hashtextextended('sairo.property_bundle.v134', 0));

DO $$
DECLARE
    cursor_id bigint;
    through_id bigint;
BEGIN
    LOOP
        SELECT max(id) INTO through_id
        FROM (
            SELECT id FROM public.customer_demand_condition
            WHERE (cursor_id IS NULL OR id > cursor_id) AND office_id IS NULL
            ORDER BY id LIMIT 1000
        ) page;
        EXIT WHEN through_id IS NULL;

        UPDATE public.customer_demand_condition d
        SET office_id = c.office_id
        FROM public.customer c
        WHERE c.id = d.customer_id
          AND (cursor_id IS NULL OR d.id > cursor_id) AND d.id <= through_id
          AND d.office_id IS NULL;

        cursor_id := through_id;
        COMMIT;
    END LOOP;
END;
$$;

DO $$
DECLARE
    misplaced text;
BEGIN
    SELECT string_agg(expected.name, ', ') INTO misplaced
    FROM (VALUES
            ('ix_customer_demand_condition_office_recent', 'public.customer_demand_condition'),
            ('ix_customer_demand_region_condition', 'public.customer_demand_region'),
            ('ix_property_office_listed_updated', 'public.property')
         ) expected(name, relation)
    WHERE to_regclass('public.' || expected.name) IS NOT NULL
      AND NOT EXISTS (
          SELECT FROM pg_index i
          WHERE i.indexrelid = to_regclass('public.' || expected.name)
            AND i.indrelid = to_regclass(expected.relation));
    IF misplaced IS NOT NULL THEN
        RAISE EXCEPTION 'V134 index name belongs to another table: %', misplaced;
    END IF;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || expected.name
FROM (VALUES
             ('ix_customer_demand_condition_office_recent', 'public.customer_demand_condition'),
             ('ix_customer_demand_region_condition', 'public.customer_demand_region'),
             ('ix_property_office_listed_updated', 'public.property')
     ) expected(name, relation)
JOIN pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
               AND i.indrelid = to_regclass(expected.relation)
WHERE NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_demand_condition_office_recent
    ON public.customer_demand_condition USING btree (office_id, id DESC);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_demand_region_condition
    ON public.customer_demand_region USING btree (demand_condition_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_listed_updated
    ON public.property USING btree (office_id, updated_at DESC, id DESC) WHERE ((deleted_at IS NULL) AND ((registration_stage)::text = 'ACTIVE'::text));

ANALYZE public.customer_demand_condition;

SELECT pg_advisory_unlock(hashtextextended('sairo.property_bundle.v134', 0));
