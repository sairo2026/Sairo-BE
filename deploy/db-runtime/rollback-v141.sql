-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V141 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.export_job, public.export_audit_event IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.export_audit_event)
        OR EXISTS (SELECT FROM public.export_job
                   WHERE status = 'CANCELLED' OR period_from IS NOT NULL OR period_to IS NOT NULL
                      OR retry_of_id IS NOT NULL) THEN
        RAISE EXCEPTION 'V141 export history exists, preserve the schema';
    END IF;
END $$;

DROP TABLE public.export_audit_event RESTRICT;
ALTER TABLE public.export_job
    DROP CONSTRAINT ck_export_job_period,
    DROP CONSTRAINT export_job_status_check,
    ADD CONSTRAINT export_job_status_check CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED')),
    DROP COLUMN period_from,
    DROP COLUMN period_to,
    DROP COLUMN retry_of_id,
    DROP COLUMN recheck_permission,
    DROP COLUMN run_token,
    DROP COLUMN worked_at,
    DROP COLUMN completed_at;
COMMIT;
