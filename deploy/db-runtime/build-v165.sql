\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '30min';
SELECT pg_advisory_lock(hashtextextended('sairo.contract_list.v165', 0));

SELECT 'DROP INDEX CONCURRENTLY public.ix_contract_list_manager_created'
FROM pg_index i
WHERE i.indexrelid = to_regclass('public.ix_contract_list_manager_created')
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_list_manager_created ON public.contract (office_id, managing_membership_id, created_at DESC, id DESC);

SELECT pg_advisory_unlock(hashtextextended('sairo.contract_list.v165', 0));
