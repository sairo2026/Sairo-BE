BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V177 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.import_upload, public.deletion_pending_object IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.import_upload
               WHERE kind IN ('SUPPORT_ATTACHMENT', 'OPERATOR_SUPPORT_ATTACHMENT'))
        OR EXISTS (SELECT FROM public.deletion_pending_object WHERE target_type = 'SUPPORT_ATTACHMENT') THEN
        RAISE EXCEPTION 'V177 support attachment upload data exists, preserve the schema';
    END IF;
END $$;

ALTER TABLE public.import_upload
    DROP CONSTRAINT import_upload_kind_check,
    ADD CONSTRAINT import_upload_kind_check CHECK (
        kind IN ('IMPORT', 'CONTRACT_DOCUMENT', 'REGISTRATION_EVIDENCE', 'PROPERTY_PHOTO'));
REVOKE INSERT ON TABLE public.import_upload, public.import_upload_part FROM sairo_operator_runtime;
REVOKE USAGE ON SEQUENCE public.import_upload_id_seq FROM sairo_operator_runtime;
COMMIT;
