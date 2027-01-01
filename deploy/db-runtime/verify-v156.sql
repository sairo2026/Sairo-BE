-- split-migration: V156__add_record_scope.sql
-- split-steps: apply
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '156')
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['office_id:bigint', 'staff_scope:character varying(20)', 'changed_by_membership_id:bigint', 'changed_at:timestamp with time zone', 'version:bigint']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.office_record_scope') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['membership_id:bigint', 'office_id:bigint', 'staff_scope:character varying(20)']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.office_record_scope_member') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['id:bigint', 'office_id:bigint', 'changed_by_membership_id:bigint', 'changed_at:timestamp with time zone', 'version:bigint', 'before_value:jsonb', 'after_value:jsonb']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.office_record_scope_history') AND attnum > 0 AND NOT attisdropped)
AND NOT EXISTS (
    SELECT FROM pg_constraint WHERE conrelid IN (to_regclass('public.office_record_scope'), to_regclass('public.office_record_scope_member'), to_regclass('public.office_record_scope_history')) AND NOT convalidated
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'office_record_scope', 'SELECT,INSERT', 'staff_scope,changed_by_membership_id,changed_at,version'),
        ('sairo_member_runtime', 'office_record_scope_member', 'SELECT,INSERT,DELETE', ''),
        ('sairo_member_runtime', 'office_record_scope_history', 'SELECT,INSERT', ''),
        ('sairo_operator_runtime', 'office_record_scope', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'office_record_scope_member', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'office_record_scope_history', 'SELECT,DELETE', '')
    ) AS want(role_name, relation, allowed, update_columns)
    WHERE EXISTS (
        SELECT FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']) AS privilege
        WHERE has_table_privilege(want.role_name, 'public.' || want.relation, privilege)
              IS DISTINCT FROM (privilege = ANY (string_to_array(want.allowed, ','))))
       OR EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attnum > 0 AND NOT a.attisdropped
          AND has_column_privilege(want.role_name, a.attrelid, a.attnum, 'UPDATE')
              IS DISTINCT FROM (a.attname = ANY (string_to_array(want.update_columns, ','))))
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.office_record_scope'), to_regclass('public.office_record_scope_member'), to_regclass('public.office_record_scope_history'), to_regclass('public.office_record_scope_history_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_record_scope_history_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_record_scope_history_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.office_record_scope_history_id_seq'), 'SELECT,UPDATE,USAGE')
AND EXISTS (
    SELECT FROM pg_attribute a JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
    WHERE a.attrelid = to_regclass('public.work_share') AND a.attname = 'can_edit'
      AND a.atttypid = 'boolean'::regtype AND a.attnotnull AND NOT a.attisdropped
      AND pg_get_expr(d.adbin, d.adrelid) = 'false'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_office_record_scope_member_office', 'CREATE INDEX ix_office_record_scope_member_office ON public.office_record_scope_member USING btree (office_id)'),
        ('ix_office_record_scope_history_office', 'CREATE INDEX ix_office_record_scope_history_office ON public.office_record_scope_history USING btree (office_id, id DESC)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
