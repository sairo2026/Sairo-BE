SET search_path = pg_catalog;

SELECT (SELECT count(*) = 1 AND bool_and(success AND script = 'V148__index_active_contract_count.sql')
        FROM public.flyway_schema_history WHERE version = '148')
    AND (SELECT count(*) = 1 AND bool_and(c.relname = 'ix_contract_active_office_count'
                                         AND i.indisvalid AND i.indisready AND i.indislive)
         FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
         WHERE i.indrelid = 'public.contract'::regclass
           AND pg_get_indexdef(i.indexrelid) = format(
               'CREATE INDEX %I ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)', c.relname));
