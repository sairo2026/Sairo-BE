SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '121'
) AND (
    SELECT count(*)
    FROM (VALUES
        ('ix_property_office_name_active', 'public.property'::regclass,
         'CREATE INDEX ix_property_office_name_active ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL)', 3),
        ('ix_property_office_name_archived', 'public.property'::regclass,
         'CREATE INDEX ix_property_office_name_archived ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL)', 3)
    ) AS expected(name, tbl, definition, natts)
    JOIN pg_catalog.pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
    WHERE i.indrelid = expected.tbl
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND i.indnatts = expected.natts AND i.indnkeyatts = 3
      AND pg_get_indexdef(i.indexrelid) = expected.definition
) = 2;
