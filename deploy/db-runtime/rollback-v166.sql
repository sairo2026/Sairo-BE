BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V166 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.import_upload, public.deletion_pending_object IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.import_upload WHERE kind = 'PROPERTY_PHOTO')
        OR EXISTS (SELECT FROM public.deletion_pending_object WHERE target_type IN ('PROPERTY_PHOTO', 'UPLOAD_PART')) THEN
        RAISE EXCEPTION 'V166 photo upload or deletion data exists, preserve the schema';
    END IF;
END $$;

ALTER TABLE public.import_upload
    DROP CONSTRAINT import_upload_kind_check,
    ADD CONSTRAINT import_upload_kind_check CHECK (
        kind IN ('IMPORT', 'CONTRACT_DOCUMENT', 'REGISTRATION_EVIDENCE'));
DROP FUNCTION public.sairo_stored_file_in_use(text);
DROP INDEX IF EXISTS public.ix_property_photo_object_key;
ALTER TABLE public.deletion_pending_object
    DROP COLUMN next_attempt_at,
    DROP COLUMN attempt_count;
COMMIT;
