\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '30min';
SELECT pg_advisory_lock(hashtextextended('sairo.contract_list.v181', 0));

DO $$
DECLARE
    expected constant text := 'CREATE INDEX ix_contract_list_manager_created ON public.contract'
        || ' USING btree (office_id, managing_membership_id, created_at DESC, id DESC)';
    existing oid := to_regclass('public.ix_contract_list_manager_created');
BEGIN
    IF existing IS NOT NULL AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indexrelid = existing AND i.indrelid = 'public.contract'::regclass
          AND pg_get_indexdef(i.indexrelid) = expected AND i.indislive
    ) THEN
        RAISE EXCEPTION 'V181 ix_contract_list_manager_created has an unexpected definition';
    END IF;
END $$;

SELECT 'DROP INDEX CONCURRENTLY public.ix_contract_list_manager_created'
FROM pg_index i
WHERE i.indexrelid = to_regclass('public.ix_contract_list_manager_created')
  AND i.indrelid = 'public.contract'::regclass AND NOT i.indisvalid AND i.indislive
  AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_contract_list_manager_created ON public.contract USING btree (office_id, managing_membership_id, created_at DESC, id DESC)'
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_list_manager_created ON public.contract (office_id, managing_membership_id, created_at DESC, id DESC);

SELECT pg_advisory_unlock(hashtextextended('sairo.contract_list.v181', 0));
