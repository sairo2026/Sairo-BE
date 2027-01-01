\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.contract_schedule.v150', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('ix_contract_payment_transaction_schedule', 'ix_task_source')
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_payment_transaction_schedule ON public.contract_payment_transaction (schedule_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_source ON public.task (source_id, source_type) WHERE source_id IS NOT NULL;

SELECT pg_advisory_unlock(hashtextextended('sairo.contract_schedule.v150', 0));
