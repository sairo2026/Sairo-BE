-- Isolated smoke reversal only. Older runtimes can keep this additive index.
\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '10min';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' OR NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.ix_contract_active_office_count')
          AND i.indrelid = 'public.contract'::regclass
          AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_contract_active_office_count ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)'
          AND obj_description(i.indexrelid, 'pg_class') = 'sairo.v148.contract_active_office_count'
    ) THEN
        RAISE EXCEPTION 'V148 reversal requires the isolated database and its own index';
    END IF;
END $$;
DROP INDEX CONCURRENTLY public.ix_contract_active_office_count;
