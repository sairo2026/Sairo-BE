SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE public.import_upload
    DROP CONSTRAINT import_upload_kind_check,
    ADD CONSTRAINT import_upload_kind_check CHECK (
        kind IN ('IMPORT', 'CONTRACT_DOCUMENT', 'REGISTRATION_EVIDENCE', 'PROPERTY_PHOTO'));

ALTER TABLE public.deletion_pending_object
    ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT now();

COMMENT ON COLUMN public.deletion_pending_object.next_attempt_at IS '파일 삭제를 다시 시도할 수 있는 시각';
