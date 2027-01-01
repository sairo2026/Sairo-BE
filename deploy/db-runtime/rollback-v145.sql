-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V145 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.import_upload IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.import_upload WHERE kind <> 'IMPORT') THEN
        RAISE EXCEPTION 'V145 document upload exists, preserve the schema';
    END IF;
END $$;

DROP INDEX public.uq_export_job_retry;
DROP INDEX public.uq_export_job_schedule;
DROP INDEX public.ix_import_upload_document_open;
ALTER TABLE public.import_upload
    DROP CONSTRAINT ck_import_upload_owner,
    DROP COLUMN kind,
    DROP COLUMN subject_id,
    DROP COLUMN user_id,
    ALTER COLUMN office_id SET NOT NULL,
    ALTER COLUMN membership_id SET NOT NULL,
    ALTER COLUMN session_id SET NOT NULL,
    ALTER COLUMN target_type SET NOT NULL;
COMMIT;
