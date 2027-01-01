-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V139 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.bulk_job, public.bulk_job_item IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.bulk_job) THEN
        RAISE EXCEPTION 'V139 bulk job history exists, preserve the schema';
    END IF;
END $$;

DROP TABLE public.bulk_job_item RESTRICT;
DROP TABLE public.bulk_job RESTRICT;
COMMIT;
