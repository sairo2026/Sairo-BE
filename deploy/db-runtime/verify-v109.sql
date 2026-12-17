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
) AND NOT EXISTS (
    SELECT FROM public.property p FULL JOIN public.property_exact_search_row r USING (id)
    WHERE p.id IS NULL OR r.id IS NULL
       OR (p.office_id, p.deleted_at IS NOT NULL, lower(p.name), lower(coalesce(p.address, '')))
          IS DISTINCT FROM (r.office_id, r.archived, r.name_folded, r.address_folded)
) AND has_table_privilege('sairo_member_runtime', 'public.property_exact_search_row', 'SELECT')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.property_exact_search_row', 'INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.property_exact_search_row', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_function_privilege('sairo_member_runtime', 'public.sairo_property_exact_search_sync()', 'EXECUTE')
  AND NOT has_function_privilege('sairo_operator_runtime', 'public.sairo_property_exact_search_sync()', 'EXECUTE');
