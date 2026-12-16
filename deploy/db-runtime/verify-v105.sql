SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '105'
    ) AND (
        SELECT count(*) FROM pg_catalog.pg_index i
        WHERE i.indisvalid AND i.indisready
          AND i.indexrelid IN (
              to_regclass('public.ix_customer_merge_log_office_primary'),
              to_regclass('public.ix_contract_office_created_active'))
    ) = 2 AND (
        SELECT count(*) FROM pg_catalog.pg_constraint c
        WHERE c.conrelid = 'public.customer_merge_log'::regclass AND c.convalidated
          AND c.conname IN ('fk_customer_merge_log_primary_office',
                            'fk_customer_merge_log_merged_office')
    ) = 2 AND EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = 'public.customer_merge_log'::regclass AND a.attname = 'office_id'
          AND a.attnotnull AND NOT a.attisdropped
    ) AND EXISTS (
        SELECT FROM pg_catalog.pg_trigger t
        WHERE NOT t.tgisinternal AND t.tgenabled = 'O' AND t.tgname = 'customer_merge_log_office'
          AND t.tgrelid = 'public.customer_merge_log'::regclass
    ) AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_proc p
        WHERE p.proname = 'sairo_customer_merge_log_office'
          AND p.pronamespace = 'public'::regnamespace
          AND (NOT p.prosecdef
               OR p.proconfig IS DISTINCT FROM ARRAY['search_path=pg_catalog, pg_temp']
               OR has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
               OR has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE'))
    ) AND NOT EXISTS (
        SELECT FROM public.customer_merge_log l
        JOIN public.customer c ON c.id = l.primary_customer_id
        WHERE l.office_id IS DISTINCT FROM c.office_id
    );
