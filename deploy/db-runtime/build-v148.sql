\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '10min';
-- Use the same session locks and order as the optional V128 list index build.
SELECT pg_advisory_lock(hashtextextended('sairo.property_address_detail_search.v126', 0));
SELECT pg_advisory_lock(hashtextextended('sairo.office_list_indexes', 0));

DO $$
DECLARE
    expected constant text := 'ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)';
    existing oid := to_regclass('public.ix_contract_active_office_count');
BEGIN
    IF (SELECT count(*) <> 1 OR NOT bool_and(success AND script = 'V148__index_active_contract_count.sql')
        FROM public.flyway_schema_history WHERE version = '148')
       OR EXISTS (SELECT FROM pg_stat_progress_create_index WHERE relid = 'public.contract'::regclass
                    AND datid = (SELECT oid FROM pg_database WHERE datname = current_database())) THEN
        RAISE EXCEPTION 'V148 requires its migration and no competing contract index build';
    END IF;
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
              OR (NOT i.indisvalid
                  AND coalesce(obj_description(existing, 'pg_class'), '') IN ('', 'sairo.v148.contract_active_office_count')))
    ) THEN
        RAISE EXCEPTION 'V148 ix_contract_active_office_count is invalid or has an unexpected definition or owner';
    END IF;
END $$;

-- Only a failed build of this exact index may be retried. Never drop a V128-owned index.
SELECT 'DROP INDEX CONCURRENTLY public.ix_contract_active_office_count'
FROM pg_index i
WHERE i.indexrelid = to_regclass('public.ix_contract_active_office_count')
  AND i.indrelid = 'public.contract'::regclass AND NOT i.indisvalid AND i.indislive
  AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_contract_active_office_count ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)'
  AND coalesce(obj_description(i.indexrelid, 'pg_class'), '') IN ('', 'sairo.v148.contract_active_office_count')
\gexec

SELECT to_regclass('public.ix_contract_active_office_count') IS NULL AS build_contract_count
\gset
\if :build_contract_count
CREATE INDEX CONCURRENTLY ix_contract_active_office_count
    ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL);
COMMENT ON INDEX public.ix_contract_active_office_count IS 'sairo.v148.contract_active_office_count';
\endif

DO $$
BEGIN
    IF NOT (SELECT count(*) = 1 AND bool_and(c.relname = 'ix_contract_active_office_count'
                                         AND i.indisvalid AND i.indisready AND i.indislive)
         FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
         WHERE i.indrelid = 'public.contract'::regclass
           AND pg_get_indexdef(i.indexrelid) = format(
               'CREATE INDEX %I ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)', c.relname)) THEN
        RAISE EXCEPTION 'V148 did not finish with one valid contract count index';
    END IF;
END $$;

SELECT pg_advisory_unlock(hashtextextended('sairo.office_list_indexes', 0));
SELECT pg_advisory_unlock(hashtextextended('sairo.property_address_detail_search.v126', 0));
