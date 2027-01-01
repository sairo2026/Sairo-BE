-- split-migration: V165__index_contract_list_by_manager.sql
-- split-steps: build
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT (SELECT count(*) = 1 AND bool_and(success AND checksum IS NOT NULL
            AND script = 'V165__index_contract_list_by_manager.sql')
        FROM public.flyway_schema_history WHERE version = '165')
AND EXISTS (
    SELECT FROM pg_index i
    WHERE i.indexrelid = to_regclass('public.ix_contract_list_manager_created')
      AND i.indisvalid AND i.indisready AND i.indislive
      AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_contract_list_manager_created ON public.contract USING btree (office_id, managing_membership_id, created_at DESC, id DESC)'
);
