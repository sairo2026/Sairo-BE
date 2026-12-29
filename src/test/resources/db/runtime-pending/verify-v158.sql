SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '158'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('export_schedule', 'next_run_at', 'timestamp with time zone', false),
        ('export_schedule', 'table_codes', 'jsonb', true),
        ('export_job', 'scheduled_for', 'timestamp with time zone', false),
        ('export_audit_event', 'export_job_id', 'bigint', false)
    ) AS want(relation, name, type, required)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND format_type(a.atttypid, a.atttypmod) = want.type
          AND a.attnotnull = want.required)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'export_schedule', 'SELECT,INSERT,UPDATE', ''),
        ('sairo_operator_runtime', 'export_schedule', 'SELECT,UPDATE,DELETE', '')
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
    WHERE acl.grantee = 0 AND c.oid IN ('public.export_schedule'::regclass)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_export_schedule_due', 'CREATE INDEX ix_export_schedule_due ON public.export_schedule USING btree (next_run_at) WHERE enabled'),
        ('uq_export_job_schedule', 'CREATE UNIQUE INDEX uq_export_job_schedule ON public.export_job USING btree (office_id, scheduled_for) WHERE (scheduled_for IS NOT NULL)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
