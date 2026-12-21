SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '110'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_proc f ON f.oid = t.tgfoid
    WHERE t.tgrelid = 'public.customer'::regclass AND t.tgname = 'customer_exact_search_sync'
      AND t.tgenabled IN ('O', 'A') AND NOT t.tgisinternal AND f.prosecdef
      AND f.oid = 'public.sairo_customer_exact_search_sync()'::regprocedure
) AND EXISTS (
    SELECT FROM pg_catalog.pg_constraint c
    WHERE c.conname = 'fk_customer_exact_search_source' AND c.contype = 'f'
      AND c.conrelid = 'public.customer_exact_search_row'::regclass
      AND c.confrelid = 'public.customer'::regclass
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
    WHERE i.indexrelid = to_regclass('public.ix_customer_exact_search_scope')
      AND i.indrelid = 'public.customer_exact_search_row'::regclass
      AND i.indisvalid AND i.indisready AND i.indpred IS NULL AND i.indnatts = 3
      AND pg_get_indexdef(i.indexrelid, 1, false) = 'office_id'
      AND pg_get_indexdef(i.indexrelid, 2, false) = 'archived'
      AND pg_get_indexdef(i.indexrelid, 3, false) = 'id'
) AND NOT EXISTS (
    SELECT FROM public.customer c FULL JOIN public.customer_exact_search_row r USING (id)
    WHERE c.id IS NULL OR r.id IS NULL
       OR (c.office_id, c.deleted_at IS NOT NULL, lower(c.name),
           public.sairo_exact_customer_phone_bits(coalesce(c.phone, '') || coalesce(c.secondary_phone, '')))
          IS DISTINCT FROM (r.office_id, r.archived, r.name_folded, r.phone_digit_bits)
) AND has_table_privilege('sairo_member_runtime', 'public.customer_exact_search_row', 'SELECT')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.customer_exact_search_row', 'INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.customer_exact_search_row', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_function_privilege('sairo_member_runtime', 'public.sairo_customer_exact_search_sync()', 'EXECUTE')
  AND NOT has_function_privilege('sairo_operator_runtime', 'public.sairo_customer_exact_search_sync()', 'EXECUTE')
  AND NOT has_function_privilege('sairo_member_runtime', 'public.sairo_exact_customer_phone_bits(text)', 'EXECUTE')
  AND NOT has_function_privilege('sairo_operator_runtime', 'public.sairo_exact_customer_phone_bits(text)', 'EXECUTE');
