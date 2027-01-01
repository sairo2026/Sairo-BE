SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '145'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('import_upload', 'kind', 'character varying(30)', true),
        ('import_upload', 'subject_id', 'bigint', false),
        ('import_upload', 'user_id', 'bigint', false),
        ('import_upload', 'office_id', 'bigint', false),
        ('import_upload', 'membership_id', 'bigint', false),
        ('import_upload', 'session_id', 'bigint', false),
        ('import_upload', 'target_type', 'character varying(10)', false)
    ) AS want(relation, name, type, required)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND format_type(a.atttypid, a.atttypmod) = want.type
          AND a.attnotnull = want.required)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('export_job', 'export_job_status_check', 'CANCELLED'),
        ('export_job', 'ck_export_job_period', 'period_to'),
        ('notification', 'notification_notification_type_check', 'EXPORT_SCHEDULE'),
        ('export_audit_event', 'export_audit_event_action_check', 'SCHEDULE_STOPPED'),
        ('export_audit_event', 'ck_export_audit_event_job', 'SCHEDULE_STOPPED')
    ) AS want(relation, name, value)
    WHERE NOT EXISTS (
        SELECT FROM pg_constraint c
        WHERE c.conrelid = to_regclass('public.' || want.relation) AND c.conname = want.name
          AND c.contype = 'c' AND c.convalidated
          AND strpos(pg_get_constraintdef(c.oid), want.value) > 0)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('uq_export_job_retry', 'CREATE UNIQUE INDEX uq_export_job_retry ON public.export_job USING btree (retry_of_id) WHERE (retry_of_id IS NOT NULL)'),
        ('uq_export_job_schedule', 'CREATE UNIQUE INDEX uq_export_job_schedule ON public.export_job USING btree (office_id, scheduled_for) WHERE (scheduled_for IS NOT NULL)'),
        ('ix_import_upload_document_open', 'CREATE INDEX ix_import_upload_document_open ON public.import_upload USING btree (user_id, id DESC) WHERE (((kind)::text <> ''IMPORT''::text) AND ((status)::text = ''UPLOADING''::text))')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
