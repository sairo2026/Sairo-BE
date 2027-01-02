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
AND EXISTS (
    SELECT FROM pg_attrdef d JOIN pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum
    WHERE d.adrelid = to_regclass('public.import_upload') AND a.attname = 'kind'
      AND pg_get_expr(d.adbin, d.adrelid) = $d$'IMPORT'::character varying$d$
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('export_job', 'export_job_status_check', $d$CHECK (((status)::text = ANY (ARRAY['PENDING'::character varying, 'COMPLETED'::character varying, 'FAILED'::character varying, 'CANCELLED'::character varying])))$d$),
        ('export_job', 'ck_export_job_period', $d$CHECK ((period_from <= period_to))$d$),
        ('notification', 'notification_notification_type_check', $d$CHECK (((notification_type)::text = ANY (ARRAY['OFFICE_REVIEW'::character varying, 'MEMBERSHIP_APPROVAL_NEEDED'::character varying, 'INVITATION'::character varying, 'ASSIGNEE_CHANGED'::character varying, 'VISIT_SCHEDULED'::character varying, 'VISIT_CONFIRMED'::character varying, 'VISIT_RESCHEDULE_NEEDED'::character varying, 'VISIT_COMPLETION_PENDING'::character varying, 'VISIT_SUPERVISION_CHECK'::character varying, 'SECURITY_ALERT'::character varying, 'NOTICE'::character varying, 'TRIAL_ENDING'::character varying, 'PLAN_CHANGED'::character varying, 'PAYMENT'::character varying, 'RETURN_SCHEDULED'::character varying, 'DELETION_SCHEDULED'::character varying, 'SUPPORT_REPLY'::character varying, 'TERMS_CHANGED'::character varying, 'CONTRACT_EXPIRY'::character varying, 'OWNER_TRANSFER'::character varying, 'PRIVACY_REQUEST'::character varying, 'CONTRACT_SCHEDULE_DUE'::character varying, 'COBROKERAGE'::character varying, 'MEMBERSHIP_RESULT'::character varying, 'EXPORT_SCHEDULE'::character varying])))$d$),
        ('export_audit_event', 'export_audit_event_action_check', $d$CHECK (((action)::text = ANY (ARRAY['REQUESTED'::character varying, 'SCHEDULED'::character varying, 'RETRIED'::character varying, 'COMPLETED'::character varying, 'FAILED'::character varying, 'PERMISSION_REVOKED'::character varying, 'CANCELLED'::character varying, 'DOWNLOAD_ISSUED'::character varying, 'FILE_DELETED'::character varying, 'SCHEDULE_SAVED'::character varying, 'SCHEDULE_STOPPED'::character varying])))$d$),
        ('export_audit_event', 'ck_export_audit_event_job', $d$CHECK (((export_job_id IS NULL) = ((action)::text = ANY (ARRAY['SCHEDULE_SAVED'::character varying, 'SCHEDULE_STOPPED'::character varying]))))$d$),
        ('import_upload', 'import_upload_kind_check', CASE WHEN EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '180')
                AND to_regprocedure('public.sairo_stored_file_in_use(text)') IS NOT NULL
                AND EXISTS (SELECT FROM pg_constraint WHERE conrelid = to_regclass('public.import_upload')
                    AND conname = 'import_upload_kind_check' AND strpos(pg_get_constraintdef(oid), 'OPERATOR_SUPPORT_ATTACHMENT') > 0)
            THEN $d$CHECK (((kind)::text = ANY (ARRAY['IMPORT'::character varying, 'CONTRACT_DOCUMENT'::character varying, 'REGISTRATION_EVIDENCE'::character varying, 'PROPERTY_PHOTO'::character varying, 'SUPPORT_ATTACHMENT'::character varying, 'OPERATOR_SUPPORT_ATTACHMENT'::character varying])))$d$
            WHEN to_regprocedure('public.sairo_stored_file_in_use(text)') IS NOT NULL
            THEN $d$CHECK (((kind)::text = ANY (ARRAY['IMPORT'::character varying, 'CONTRACT_DOCUMENT'::character varying, 'REGISTRATION_EVIDENCE'::character varying, 'PROPERTY_PHOTO'::character varying])))$d$
            ELSE $d$CHECK (((kind)::text = ANY (ARRAY['IMPORT'::character varying, 'CONTRACT_DOCUMENT'::character varying, 'REGISTRATION_EVIDENCE'::character varying])))$d$ END),
        ('import_upload', 'ck_import_upload_owner', $d$CHECK ( CASE WHEN ((kind)::text = 'IMPORT'::text) THEN ((office_id IS NOT NULL) AND (membership_id IS NOT NULL) AND (session_id IS NOT NULL) AND (target_type IS NOT NULL)) ELSE ((subject_id IS NOT NULL) AND (user_id IS NOT NULL)) END)$d$)
    ) AS want(relation, name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_constraint c
        WHERE c.conrelid = to_regclass('public.' || want.relation) AND c.conname = want.name
          AND c.contype = 'c' AND c.convalidated
          AND regexp_replace(regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\s+', ' ', 'g'),
                  '\(\(ARRAY\[([^]]*)\]\)::text\[\]\)', '(ARRAY[\1])', 'g'),
                  '\((''[^'']*''::character varying)\)::text', '\1', 'g') = want.definition)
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
