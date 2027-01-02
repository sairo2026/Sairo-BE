SET search_path = pg_catalog, public;

WITH operator_upload AS (
    SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '177')
           AND has_table_privilege('sairo_operator_runtime', to_regclass('public.import_upload'), 'INSERT') AS added
)
SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '142'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('contract', 'imported', 'boolean', false),
        ('import_record_link', 'saved_values', 'jsonb', false),
        ('import_batch', 'session_id', 'bigint', false),
        ('import_batch', 'assignee_membership_id', 'bigint', false),
        ('import_batch', 'corrected_version', 'bigint', false),
        ('import_batch', 'correction_base_version', 'bigint', false),
        ('import_session', 'auto_created', 'boolean', true),
        ('import_session', 'run_requested_at', 'timestamp with time zone', false),
        ('import_session', 'run_batch_ids', 'bigint[]', false),
        ('import_session', 'run_batch_versions', 'bigint[]', false),
        ('import_session', 'run_generation', 'bigint', true),
        ('import_session', 'run_position', 'integer', true),
        ('import_session', 'stopped_reason', 'character varying(30)', false),
        ('import_upload', 'selected_sheet_name', 'character varying(255)', false),
        ('import_upload', 'sheet_names', 'text[]', false),
        ('import_upload', 'run_token', 'integer', true),
        ('import_upload_part', 'object_key', 'character varying(500)', true)
    ) AS want(relation, name, type, required)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND format_type(a.atttypid, a.atttypmod) = want.type
          AND a.attnotnull = want.required)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'import_session', 'SELECT,INSERT,UPDATE', ''),
        ('sairo_operator_runtime', 'import_session', 'SELECT,DELETE', ''),
        ('sairo_member_runtime', 'import_upload', 'SELECT,INSERT,UPDATE', ''),
        ('sairo_operator_runtime', 'import_upload', CASE WHEN (SELECT added FROM operator_upload) THEN 'SELECT,INSERT,DELETE' ELSE 'SELECT,DELETE' END, 'status,failure_code,updated_at'),
        ('sairo_member_runtime', 'import_upload_part', 'SELECT,INSERT,DELETE', ''),
        ('sairo_operator_runtime', 'import_upload_part', CASE WHEN (SELECT added FROM operator_upload) THEN 'SELECT,INSERT,DELETE' ELSE 'SELECT,DELETE' END, '')
    ) AS want(role_name, relation, allowed, update_columns)
    WHERE EXISTS (
        SELECT FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']) AS privilege
        WHERE has_table_privilege(want.role_name, 'public.' || want.relation, privilege)
              IS DISTINCT FROM (privilege = ANY (string_to_array(want.allowed, ','))))
       OR ('UPDATE' <> ALL (string_to_array(want.allowed, ',')) AND EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attnum > 0 AND NOT a.attisdropped
          AND has_column_privilege(want.role_name, a.attrelid, a.attnum, 'UPDATE')
              IS DISTINCT FROM (a.attname = ANY (string_to_array(want.update_columns, ',')))))
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.import_session'), to_regclass('public.import_upload'), to_regclass('public.import_upload_part'), to_regclass('public.import_session_id_seq'), to_regclass('public.import_upload_id_seq'))
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'import_session_id_seq', true),
        ('sairo_operator_runtime', 'import_session_id_seq', false),
        ('sairo_member_runtime', 'import_upload_id_seq', true),
        ('sairo_operator_runtime', 'import_upload_id_seq', (SELECT added FROM operator_upload))
    ) AS want(role_name, sequence, allowed)
    WHERE has_sequence_privilege(want.role_name, 'public.' || want.sequence, 'USAGE') IS DISTINCT FROM want.allowed
       OR has_sequence_privilege(want.role_name, 'public.' || want.sequence, 'SELECT, UPDATE')
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_import_session_office', 'CREATE INDEX ix_import_session_office ON public.import_session USING btree (office_id, id DESC)'),
        ('ix_import_session_running', 'CREATE INDEX ix_import_session_running ON public.import_session USING btree (office_id, id) WHERE ((status)::text = ''RUNNING''::text)'),
        ('ix_import_upload_office', 'CREATE INDEX ix_import_upload_office ON public.import_upload USING btree (office_id, id DESC)'),
        ('ix_import_upload_session', 'CREATE INDEX ix_import_upload_session ON public.import_upload USING btree (session_id, id DESC)'),
        ('ix_import_upload_active', 'CREATE INDEX ix_import_upload_active ON public.import_upload USING btree (id) WHERE ((status)::text = ANY ((ARRAY[''UPLOADING''::character varying, ''SPLITTING''::character varying])::text[]))')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND regexp_replace(pg_get_indexdef(i.indexrelid), '::(character varying|text)(\[\])?|[()]', '', 'g')
              = regexp_replace(want.definition, '::(character varying|text)(\[\])?|[()]', '', 'g'))
);
