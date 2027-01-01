SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '136'
) AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_property_office_name_active', 'public.property', $d$USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL)$d$),
        ('ix_property_office_name_archived', 'public.property', $d$USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL)$d$),
        ('ix_property_office_building_key', 'public.property', $d$USING btree (office_id, lower(regexp_replace(regexp_replace((COALESCE(address, ''::character varying))::text, '\s+'::text, ' '::text, 'g'::text), '(?<![0-9]) | (?![0-9])'::text, ''::text, 'g'::text)), id DESC) WHERE (deleted_at IS NULL)$d$)
    ) expected(name, relation, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indexrelid = to_regclass('public.' || expected.name)
          AND i.indrelid = to_regclass(expected.relation)
          AND i.indisvalid AND i.indisready
          AND replace(pg_get_indexdef(i.indexrelid), 'public.gin_trgm_ops', 'gin_trgm_ops')
              = 'CREATE INDEX ' || expected.name || ' ON ' || expected.relation || ' ' || expected.definition
    )
);
