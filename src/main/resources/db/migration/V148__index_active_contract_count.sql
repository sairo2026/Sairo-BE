-- Split deployments create this index online after Flyway. Keep a matching V128 index intact.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
DECLARE
    expected constant text := 'ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)';
    existing oid := to_regclass('public.ix_contract_active_office_count');
    deferred boolean := current_setting('sairo.defer_customer_phone_pair_backfill', true)
                        IS NOT DISTINCT FROM 'on';
BEGIN
    IF EXISTS (
        SELECT FROM pg_catalog.pg_index i JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
        WHERE i.indrelid = 'public.contract'::regclass AND c.relname <> 'ix_contract_active_office_count'
          AND pg_get_indexdef(i.indexrelid) = format('CREATE INDEX %I %s', c.relname, expected)
    ) THEN
        RAISE EXCEPTION 'V148 equivalent contract index already exists under another name';
    END IF;
    IF existing IS NOT NULL AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indexrelid = existing AND i.indrelid = 'public.contract'::regclass
          AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_contract_active_office_count ' || expected
          AND i.indislive AND ((i.indisvalid AND i.indisready)
              OR (deferred AND NOT i.indisvalid
                  AND coalesce(obj_description(existing, 'pg_class'), '') IN ('', 'sairo.v148.contract_active_office_count')))
    ) THEN
        RAISE EXCEPTION 'V148 ix_contract_active_office_count is invalid or has an unexpected definition or owner';
    END IF;
    IF existing IS NULL AND NOT deferred THEN
        CREATE INDEX ix_contract_active_office_count ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL);
        COMMENT ON INDEX public.ix_contract_active_office_count IS 'sairo.v148.contract_active_office_count';
    END IF;
END $$;
