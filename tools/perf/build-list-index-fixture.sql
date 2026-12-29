\ir require-property-fixture.sql

SET lock_timeout = '3s';
SET statement_timeout = '10min';

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_active
    ON public.property (office_id, name, id DESC)
    WHERE deleted_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_archived
    ON public.property (office_id, name, id DESC)
    WHERE deleted_at IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_active_office_count
    ON public.contract (office_id)
    WHERE duplicate_excluded_at IS NULL;

DO $$
BEGIN
    IF (SELECT count(*)
        FROM pg_index i
        JOIN pg_class c ON c.oid = i.indexrelid
        JOIN (VALUES
            ('ix_property_office_name_active',
             'CREATE INDEX ix_property_office_name_active ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL)'),
            ('ix_property_office_name_archived',
             'CREATE INDEX ix_property_office_name_archived ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL)'),
            ('ix_contract_active_office_count',
             'CREATE INDEX ix_contract_active_office_count ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)')
        ) AS expected (name, definition) ON expected.name = c.relname
        WHERE c.relnamespace = 'public'::regnamespace
          AND i.indisvalid AND i.indisready AND i.indislive
          AND pg_get_indexdef(i.indexrelid, 0, false) = expected.definition) <> 3 THEN
        RAISE EXCEPTION 'List index fixture is missing, invalid or has an unexpected definition';
    END IF;
END;
$$;

SELECT c.relname, pg_relation_size(c.oid) AS bytes, pg_get_indexdef(c.oid)
FROM pg_class c
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('ix_property_office_name_active', 'ix_property_office_name_archived',
                    'ix_contract_active_office_count')
ORDER BY c.relname;
