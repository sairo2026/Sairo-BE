\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.export_job_unique.v145', 0));

DO $$
DECLARE
    misplaced text;
BEGIN
    SELECT string_agg(expected.name, ', ') INTO misplaced
    FROM (VALUES
            ('uq_export_job_retry', 'public.export_job'),
            ('uq_export_job_schedule', 'public.export_job')
         ) expected(name, relation)
    WHERE to_regclass('public.' || expected.name) IS NOT NULL
      AND NOT EXISTS (
          SELECT FROM pg_index i
          WHERE i.indexrelid = to_regclass('public.' || expected.name)
            AND i.indrelid = to_regclass(expected.relation));
    IF misplaced IS NOT NULL THEN
        RAISE EXCEPTION 'V145 index name belongs to another table: %', misplaced;
    END IF;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || expected.name
FROM (VALUES
            ('uq_export_job_retry', 'public.export_job'),
            ('uq_export_job_schedule', 'public.export_job')
     ) expected(name, relation)
JOIN pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
               AND i.indrelid = to_regclass(expected.relation)
WHERE NOT i.indisvalid
\gexec

CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS uq_export_job_retry ON public.export_job (retry_of_id) WHERE retry_of_id IS NOT NULL;
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS uq_export_job_schedule ON public.export_job (office_id, scheduled_for) WHERE scheduled_for IS NOT NULL;

SELECT pg_advisory_unlock(hashtextextended('sairo.export_job_unique.v145', 0));
