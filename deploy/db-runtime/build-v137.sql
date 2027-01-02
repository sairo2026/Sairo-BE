\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_bundle.v137', 0));

ALTER TABLE public.customer_demand_condition
    VALIDATE CONSTRAINT ck_customer_demand_condition_end;
ALTER TABLE public.property VALIDATE CONSTRAINT ck_property_area_source;

DO $$
DECLARE
    misplaced text;
BEGIN
    SELECT string_agg(expected.name, ', ') INTO misplaced
    FROM (VALUES
            ('ix_property_building_name_trgm', 'public.property'),
            ('ix_property_offer_property_status', 'public.property_offer')
         ) expected(name, relation)
    WHERE to_regclass('public.' || expected.name) IS NOT NULL
      AND NOT EXISTS (
          SELECT FROM pg_index i
          WHERE i.indexrelid = to_regclass('public.' || expected.name)
            AND i.indrelid = to_regclass(expected.relation));
    IF misplaced IS NOT NULL THEN
        RAISE EXCEPTION 'V137 index name belongs to another table: %', misplaced;
    END IF;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || expected.name
FROM (VALUES
             ('ix_property_building_name_trgm', 'public.property'),
             ('ix_property_offer_property_status', 'public.property_offer')
     ) expected(name, relation)
JOIN pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
               AND i.indrelid = to_regclass(expected.relation)
WHERE NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_building_name_trgm
    ON public.property USING gin (lower((building_name)::text) public.gin_trgm_ops) WHERE (building_name IS NOT NULL);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_offer_property_status
    ON public.property_offer USING btree (property_id, status);

SELECT pg_advisory_unlock(hashtextextended('sairo.property_bundle.v137', 0));
