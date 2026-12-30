\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_bundle.v136', 0));

DO $$
DECLARE
    misplaced text;
BEGIN
    SELECT string_agg(expected.name, ', ') INTO misplaced
    FROM (VALUES
            ('ix_property_office_name_active', 'public.property'),
            ('ix_property_office_name_archived', 'public.property'),
            ('ix_property_office_building_key', 'public.property')
         ) expected(name, relation)
    WHERE to_regclass('public.' || expected.name) IS NOT NULL
      AND NOT EXISTS (
          SELECT FROM pg_index i
          WHERE i.indexrelid = to_regclass('public.' || expected.name)
            AND i.indrelid = to_regclass(expected.relation));
    IF misplaced IS NOT NULL THEN
        RAISE EXCEPTION 'V136 index name belongs to another table: %', misplaced;
    END IF;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || expected.name
FROM (VALUES
             ('ix_property_office_name_active', 'public.property'),
             ('ix_property_office_name_archived', 'public.property'),
             ('ix_property_office_building_key', 'public.property')
     ) expected(name, relation)
JOIN pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
               AND i.indrelid = to_regclass(expected.relation)
WHERE NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_active
    ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_archived
    ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_building_key
    ON public.property USING btree (office_id, lower(regexp_replace(regexp_replace((COALESCE(address, ''::character varying))::text, '\s+'::text, ' '::text, 'g'::text), '(?<![0-9]) | (?![0-9])'::text, ''::text, 'g'::text)), id DESC) WHERE (deleted_at IS NULL);

SELECT pg_advisory_unlock(hashtextextended('sairo.property_bundle.v136', 0));
