SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '109'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index
    WHERE indexrelid = to_regclass('public.ix_customer_office_active_name_id')
      AND indrelid = 'public.customer'::regclass AND indisvalid AND indisready
) AND EXISTS (
    SELECT FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_proc f ON f.oid = t.tgfoid
    WHERE t.tgrelid = 'public.property'::regclass AND t.tgname = 'property_exact_search_sync'
      AND t.tgenabled IN ('O', 'A') AND NOT t.tgisinternal AND f.prosecdef
      AND f.oid = 'public.sairo_property_exact_search_sync()'::regprocedure
) AND EXISTS (
    SELECT FROM pg_catalog.pg_constraint c
    WHERE c.conname = 'fk_property_exact_search_source' AND c.contype = 'f'
      AND c.conrelid = 'public.property_exact_search_row'::regclass
      AND c.confrelid = 'public.property'::regclass
      AND c.confdeltype = 'c' AND c.condeferrable AND c.condeferred AND c.convalidated
      AND (SELECT array_agg(a.attname::text ORDER BY k.position)
           FROM unnest(c.conkey) WITH ORDINALITY k(attnum, position)
           JOIN pg_catalog.pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum)
          = ARRAY['id', 'office_id']
      AND (SELECT array_agg(a.attname::text ORDER BY k.position)
           FROM unnest(c.confkey) WITH ORDINALITY k(attnum, position)
           JOIN pg_catalog.pg_attribute a ON a.attrelid = c.confrelid AND a.attnum = k.attnum)
          = ARRAY['id', 'office_id']
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.ix_property_exact_search_scope')
      AND i.indrelid = 'public.property_exact_search_row'::regclass
      AND i.indisvalid AND i.indisready AND i.indpred IS NULL AND i.indnatts = 2
      AND pg_get_indexdef(i.indexrelid, 1, false) = 'office_id'
      AND pg_get_indexdef(i.indexrelid, 2, false) = 'id'
) AND NOT EXISTS (
    SELECT FROM (SELECT * FROM public.property WHERE deleted_at IS NULL) p
    FULL JOIN public.property_exact_search_row r USING (id)
    WHERE p.id IS NULL OR r.id IS NULL
       OR (p.office_id, lower(p.name), lower(coalesce(p.address, '')))
          IS DISTINCT FROM (r.office_id, r.name_folded, r.address_folded)
) AND has_table_privilege('sairo_member_runtime', 'public.property_exact_search_row', 'SELECT')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.property_exact_search_row', 'INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.property_exact_search_row', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_function_privilege('sairo_member_runtime', 'public.sairo_property_exact_search_sync()', 'EXECUTE')
  AND NOT has_function_privilege('sairo_operator_runtime', 'public.sairo_property_exact_search_sync()', 'EXECUTE');
