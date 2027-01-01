-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V142 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.contract, public.import_record_link, public.import_batch,
    public.import_session, public.import_upload, public.import_upload_part IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.import_session)
        OR EXISTS (SELECT FROM public.import_upload)
        OR EXISTS (SELECT FROM public.contract WHERE imported)
        OR EXISTS (SELECT FROM public.import_record_link WHERE saved_values IS NOT NULL)
        OR EXISTS (SELECT FROM public.import_batch
                   WHERE assignee_membership_id IS NOT NULL OR corrected_version IS NOT NULL) THEN
        RAISE EXCEPTION 'V142 import session, contract or correction data exists, preserve the schema';
    END IF;
END $$;

DROP TABLE public.import_upload_part RESTRICT;
DROP TABLE public.import_upload RESTRICT;
ALTER TABLE public.import_batch
    DROP COLUMN session_id,
    DROP COLUMN assignee_membership_id,
    DROP COLUMN corrected_version,
    DROP COLUMN correction_base_version;
DROP TABLE public.import_session RESTRICT;
ALTER TABLE public.contract DROP COLUMN imported;
ALTER TABLE public.import_record_link DROP COLUMN saved_values;
COMMIT;
