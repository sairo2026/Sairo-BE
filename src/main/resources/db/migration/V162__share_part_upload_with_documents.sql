SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE public.import_upload
    ADD COLUMN kind varchar(30) NOT NULL DEFAULT 'IMPORT'
        CHECK (kind IN ('IMPORT', 'CONTRACT_DOCUMENT', 'REGISTRATION_EVIDENCE')),
    ADD COLUMN subject_id bigint,
    ADD COLUMN user_id bigint,
    ALTER COLUMN office_id DROP NOT NULL,
    ALTER COLUMN membership_id DROP NOT NULL,
    ALTER COLUMN session_id DROP NOT NULL,
    ALTER COLUMN target_type DROP NOT NULL,
    ADD CONSTRAINT ck_import_upload_owner CHECK (
        CASE WHEN kind = 'IMPORT'
             THEN office_id IS NOT NULL AND membership_id IS NOT NULL
                  AND session_id IS NOT NULL AND target_type IS NOT NULL
             ELSE subject_id IS NOT NULL AND user_id IS NOT NULL END);

CREATE INDEX ix_import_upload_document_open ON public.import_upload (user_id, id DESC)
    WHERE kind <> 'IMPORT' AND status = 'UPLOADING';
