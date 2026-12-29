\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.export_job_unique.v162', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('uq_export_job_retry', 'uq_export_job_schedule')
  AND NOT i.indisvalid
\gexec

CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS uq_export_job_retry ON public.export_job (retry_of_id) WHERE retry_of_id IS NOT NULL;
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS uq_export_job_schedule ON public.export_job (office_id, scheduled_for) WHERE scheduled_for IS NOT NULL;

SELECT pg_advisory_unlock(hashtextextended('sairo.export_job_unique.v162', 0));
