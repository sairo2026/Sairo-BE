\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_bundle.v133', 0));

DO $$
DECLARE
    misplaced text;
BEGIN
    SELECT string_agg(expected.name, ', ') INTO misplaced
    FROM (VALUES
            ('ix_property_photo_property_order', 'public.property_photo')
         ) expected(name, relation)
    WHERE to_regclass('public.' || expected.name) IS NOT NULL
      AND NOT EXISTS (
          SELECT FROM pg_index i
          WHERE i.indexrelid = to_regclass('public.' || expected.name)
            AND i.indrelid = to_regclass(expected.relation));
    IF misplaced IS NOT NULL THEN
        RAISE EXCEPTION 'V133 index name belongs to another table: %', misplaced;
    END IF;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || expected.name
FROM (VALUES
             ('ix_property_photo_property_order', 'public.property_photo')
     ) expected(name, relation)
JOIN pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
               AND i.indrelid = to_regclass(expected.relation)
WHERE NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_photo_property_order
    ON public.property_photo USING btree (property_id, sort_order, id);

SELECT pg_advisory_unlock(hashtextextended('sairo.property_bundle.v133', 0));
