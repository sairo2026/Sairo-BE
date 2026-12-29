SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '138'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('export_job', 'period_from', 'date', false),
        ('export_job', 'period_to', 'date', false),
        ('export_job', 'retry_of_id', 'bigint', false),
        ('export_job', 'recheck_permission', 'boolean', false),
        ('export_job', 'run_token', 'integer', true),
        ('export_job', 'worked_at', 'timestamp with time zone', false),
        ('export_job', 'completed_at', 'timestamp with time zone', false)
    ) AS want(relation, name, type, required)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND format_type(a.atttypid, a.atttypmod) = want.type
          AND a.attnotnull = want.required)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'export_audit_event', 'SELECT,INSERT', ''),
        ('sairo_operator_runtime', 'export_audit_event', 'SELECT,INSERT,DELETE', '')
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
    WHERE acl.grantee = 0 AND c.oid IN ('public.export_audit_event'::regclass, 'public.export_audit_event_id_seq'::regclass)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'export_audit_event_id_seq', true),
        ('sairo_operator_runtime', 'export_audit_event_id_seq', true)
    ) AS want(role_name, sequence, allowed)
    WHERE has_sequence_privilege(want.role_name, 'public.' || want.sequence, 'USAGE') IS DISTINCT FROM want.allowed
       OR has_sequence_privilege(want.role_name, 'public.' || want.sequence, 'SELECT, UPDATE')
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('uq_export_job_retry', 'CREATE UNIQUE INDEX uq_export_job_retry ON public.export_job USING btree (retry_of_id) WHERE (retry_of_id IS NOT NULL)'),
        ('ix_export_audit_event_job', 'CREATE INDEX ix_export_audit_event_job ON public.export_audit_event USING btree (export_job_id, id)'),
        ('ix_export_audit_event_office', 'CREATE INDEX ix_export_audit_event_office ON public.export_audit_event USING btree (office_id)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
