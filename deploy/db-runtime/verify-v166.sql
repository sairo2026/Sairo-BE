-- split-migration: V166__allow_property_photo_part_upload.sql
-- split-steps: none
-- split-rollback: yes

SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '166'
)
AND EXISTS (
    SELECT FROM pg_attribute a JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
    WHERE a.attrelid = to_regclass('public.deletion_pending_object') AND a.attname = 'next_attempt_at'
      AND NOT a.attisdropped AND a.attnotnull
      AND format_type(a.atttypid, a.atttypmod) = 'timestamp with time zone'
      AND pg_get_expr(d.adbin, d.adrelid) = 'now()'
)
AND EXISTS (
    SELECT FROM pg_constraint c
    WHERE c.conrelid = to_regclass('public.import_upload') AND c.conname = 'import_upload_kind_check'
      AND c.contype = 'c' AND c.convalidated
      AND strpos(pg_get_constraintdef(c.oid), '''PROPERTY_PHOTO''') > 0
)
AND NOT EXISTS (
    SELECT FROM (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) AS roles(role_name)
    CROSS JOIN unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE']) AS privilege
    WHERE NOT has_table_privilege(roles.role_name, to_regclass('public.deletion_pending_object'), privilege)
);
