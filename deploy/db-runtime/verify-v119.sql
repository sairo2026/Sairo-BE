SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '119'
) AND (
    SELECT count(*)
    FROM (VALUES
        ('ix_customer_office_created_active', 'public.customer'::regclass,
         'CREATE INDEX ix_customer_office_created_active ON public.customer USING btree (office_id, created_at DESC, id DESC) WHERE (deleted_at IS NULL)', 3),
        ('ix_customer_office_created_archived', 'public.customer'::regclass,
         'CREATE INDEX ix_customer_office_created_archived ON public.customer USING btree (office_id, created_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)', 3),
        ('ix_property_office_created_active', 'public.property'::regclass,
         'CREATE INDEX ix_property_office_created_active ON public.property USING btree (office_id, created_at DESC, id DESC) WHERE (deleted_at IS NULL)', 3),
        ('ix_property_office_created_archived', 'public.property'::regclass,
         'CREATE INDEX ix_property_office_created_archived ON public.property USING btree (office_id, created_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)', 3),
        ('ix_customer_office_updated_cover', 'public.customer'::regclass,
         'CREATE INDEX ix_customer_office_updated_cover ON public.customer USING btree (office_id, updated_at DESC, id DESC) INCLUDE (name, phone, secondary_phone) WHERE (deleted_at IS NULL)', 6)
    ) AS expected(name, tbl, definition, natts)
    JOIN pg_catalog.pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
    WHERE i.indrelid = expected.tbl
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND i.indnatts = expected.natts AND i.indnkeyatts = 3
      AND pg_get_indexdef(i.indexrelid) = expected.definition
) = 5 AND (
    SELECT count(*) = 2 FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = 'public'::regnamespace AND p.prosecdef
      AND p.proconfig IS NOT DISTINCT FROM ARRAY['search_path=pg_catalog, pg_temp']
      AND ((p.proname = 'sairo_customer_summary_after_statement'
            AND position('pg_trigger_depth() > 1' IN p.prosrc) > 0)
        OR (p.proname = 'sairo_customer_summary_compact'
            AND position('LIMIT (CASE WHEN force THEN NULL ELSE 10000 END)' IN p.prosrc) > 0))
      AND NOT has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
);
