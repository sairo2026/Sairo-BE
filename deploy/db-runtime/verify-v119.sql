SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '119'
) AND (
    SELECT count(*)
    FROM (VALUES
        ('ix_customer_office_created_active', 'public.customer'::regclass,
         'CREATE INDEX ix_customer_office_created_active ON public.customer USING btree (office_id, created_at DESC, id DESC) WHERE (deleted_at IS NULL)'),
        ('ix_customer_office_created_archived', 'public.customer'::regclass,
         'CREATE INDEX ix_customer_office_created_archived ON public.customer USING btree (office_id, created_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)'),
        ('ix_property_office_created_active', 'public.property'::regclass,
         'CREATE INDEX ix_property_office_created_active ON public.property USING btree (office_id, created_at DESC, id DESC) WHERE (deleted_at IS NULL)'),
        ('ix_property_office_created_archived', 'public.property'::regclass,
         'CREATE INDEX ix_property_office_created_archived ON public.property USING btree (office_id, created_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)')
    ) AS expected(name, tbl, definition)
    JOIN pg_catalog.pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
    WHERE i.indrelid = expected.tbl
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND i.indnatts = 3 AND i.indnkeyatts = 3
      AND pg_get_indexdef(i.indexrelid) = expected.definition
) = 4;
