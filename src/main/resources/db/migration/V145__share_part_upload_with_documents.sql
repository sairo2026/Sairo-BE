SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

ALTER TABLE public.export_job VALIDATE CONSTRAINT export_job_status_check;
ALTER TABLE public.export_job VALIDATE CONSTRAINT ck_export_job_period;
ALTER TABLE public.notification VALIDATE CONSTRAINT notification_notification_type_check;
ALTER TABLE public.export_audit_event VALIDATE CONSTRAINT export_audit_event_action_check;
ALTER TABLE public.export_audit_event VALIDATE CONSTRAINT ck_export_audit_event_job;

DO $$
DECLARE
    item record;
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS NOT DISTINCT FROM 'on' THEN
        RETURN;
    END IF;
    FOR item IN
        SELECT * FROM (VALUES
            ('uq_export_job_retry', '(retry_of_id) WHERE retry_of_id IS NOT NULL'),
            ('uq_export_job_schedule', '(office_id, scheduled_for) WHERE scheduled_for IS NOT NULL')
        ) AS planned(name, definition)
    LOOP
        IF to_regclass('public.' || item.name) IS NULL THEN
            EXECUTE format('CREATE UNIQUE INDEX %I ON public.export_job %s', item.name, item.definition);
        ELSIF NOT EXISTS (
            SELECT FROM pg_catalog.pg_index
            WHERE indexrelid = to_regclass('public.' || item.name)
              AND indrelid = 'public.export_job'::regclass
              AND indisvalid AND indisunique
        ) THEN
            RAISE EXCEPTION '% is invalid; rebuild it concurrently first', item.name;
        END IF;
    END LOOP;
END;
$$;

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
