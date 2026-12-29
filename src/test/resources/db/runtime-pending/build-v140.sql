\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.import_links_and_contracts.v140', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('ix_import_record_link_batch', 'ix_import_batch_executing', 'ix_import_batch_session', 'ix_contract_previous', 'ix_contract_duplicate_of', 'ix_contract_followup_task_contract', 'ix_contract_fee_contract')
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_import_record_link_batch ON public.import_record_link (batch_id, id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_import_batch_executing ON public.import_batch (id) WHERE status = 'EXECUTING';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_import_batch_session ON public.import_batch (session_id, id) WHERE session_id IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_previous ON public.contract (previous_contract_id) WHERE previous_contract_id IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_duplicate_of ON public.contract (duplicate_of_contract_id) WHERE duplicate_of_contract_id IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_followup_task_contract ON public.contract_followup_task (contract_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_fee_contract ON public.contract_fee (contract_id);

SELECT pg_advisory_unlock(hashtextextended('sairo.import_links_and_contracts.v140', 0));
