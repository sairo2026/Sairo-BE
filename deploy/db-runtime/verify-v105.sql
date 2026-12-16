SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '105'
    ) AND (
        SELECT count(*) FROM pg_catalog.pg_index i
        WHERE i.indisvalid AND i.indisready
          AND i.indexrelid IN (
              to_regclass('public.ix_customer_merge_log_office_primary'),
              to_regclass('public.ix_contract_office_created_active'))
          AND regexp_replace(pg_catalog.pg_get_indexdef(i.indexrelid), ' ON (public\.)?', ' ON ') IN (
              'CREATE INDEX ix_customer_merge_log_office_primary ON customer_merge_log USING btree (office_id, primary_customer_id)',
              'CREATE INDEX ix_contract_office_created_active ON contract USING btree (office_id, created_at DESC, id DESC) WHERE (duplicate_excluded_at IS NULL)')
    ) = 2 AND (
        SELECT count(*) FROM pg_catalog.pg_constraint c
        WHERE c.conrelid = 'public.customer_merge_log'::regclass AND c.convalidated
          AND c.conname = 'fk_customer_merge_log_primary_office'
          AND c.contype = 'f' AND c.confrelid = 'public.customer'::regclass
          AND ARRAY(
              SELECT a.attname FROM unnest(c.conkey) WITH ORDINALITY k(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
              ORDER BY k.ord) = ARRAY['primary_customer_id', 'office_id']::name[]
          AND ARRAY(
              SELECT a.attname FROM unnest(c.confkey) WITH ORDINALITY k(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = c.confrelid AND a.attnum = k.attnum
              ORDER BY k.ord) = ARRAY['id', 'office_id']::name[]
    ) = 1 AND EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = 'public.customer_merge_log'::regclass AND a.attname = 'office_id'
          AND a.attnotnull AND NOT a.attisdropped
    ) AND EXISTS (
        SELECT FROM pg_catalog.pg_trigger t
        WHERE NOT t.tgisinternal AND t.tgenabled = 'O' AND t.tgname = 'customer_merge_log_office'
          AND t.tgrelid = 'public.customer_merge_log'::regclass
          AND t.tgfoid = to_regprocedure('public.sairo_customer_merge_log_office()')
          AND t.tgtype = 23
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
