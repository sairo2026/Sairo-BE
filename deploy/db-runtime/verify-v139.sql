SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '139'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('bulk_job', 'run_token', 'integer', true),
        ('bulk_job', 'run_by_role', 'character varying(10)', true),
        ('bulk_job', 'finished_at', 'timestamp with time zone', false),
        ('bulk_job_item', 'target_version', 'bigint', true),
        ('bulk_job_item', 'assigned_membership_id', 'bigint', false)
    ) AS want(relation, name, type, required)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND format_type(a.atttypid, a.atttypmod) = want.type
          AND a.attnotnull = want.required)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'bulk_job', 'SELECT,INSERT,UPDATE', ''),
        ('sairo_operator_runtime', 'bulk_job', 'SELECT,DELETE', 'updated_at'),
        ('sairo_member_runtime', 'bulk_job_item', 'SELECT,INSERT,UPDATE', ''),
        ('sairo_operator_runtime', 'bulk_job_item', 'SELECT,DELETE', '')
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
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.bulk_job'), to_regclass('public.bulk_job_item'), to_regclass('public.bulk_job_id_seq'))
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'bulk_job_id_seq', true),
        ('sairo_operator_runtime', 'bulk_job_id_seq', false)
    ) AS want(role_name, sequence, allowed)
    WHERE has_sequence_privilege(want.role_name, 'public.' || want.sequence, 'USAGE') IS DISTINCT FROM want.allowed
       OR has_sequence_privilege(want.role_name, 'public.' || want.sequence, 'SELECT, UPDATE')
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_bulk_job_office', 'CREATE INDEX ix_bulk_job_office ON public.bulk_job USING btree (office_id, id DESC)'),
        ('ix_bulk_job_active', 'CREATE INDEX ix_bulk_job_active ON public.bulk_job USING btree (id) WHERE ((status)::text = ANY ((ARRAY[''PENDING''::character varying, ''RUNNING''::character varying])::text[]))'),
        ('ix_bulk_job_finished', 'CREATE INDEX ix_bulk_job_finished ON public.bulk_job USING btree (finished_at, id) WHERE (finished_at IS NOT NULL)'),
        ('ix_bulk_job_source_batch', 'CREATE INDEX ix_bulk_job_source_batch ON public.bulk_job USING btree (source_batch_id) WHERE (source_batch_id IS NOT NULL)'),
        ('ix_bulk_job_item_result', 'CREATE INDEX ix_bulk_job_item_result ON public.bulk_job_item USING btree (job_id, result, item_no)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND regexp_replace(pg_get_indexdef(i.indexrelid), '::(character varying|text)(\[\])?|[()]', '', 'g')
              = regexp_replace(want.definition, '::(character varying|text)(\[\])?|[()]', '', 'g'))
);
