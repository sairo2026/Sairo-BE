-- split-migration: V166__allow_property_photo_part_upload.sql
-- split-steps: apply
-- split-rollback: yes

SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '166'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('deletion_pending_object', 'next_attempt_at', 'timestamp with time zone', 'now()'),
        ('deletion_pending_object', 'attempt_count', 'integer', '0'),
        ('import_upload', 'kind', 'character varying(30)', $d$'IMPORT'::character varying$d$)
    ) AS want(relation, name, type, fallback)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND a.attnotnull
          AND format_type(a.atttypid, a.atttypmod) = want.type
          AND pg_get_expr(d.adbin, d.adrelid) = want.fallback)
)
AND EXISTS (
    SELECT FROM pg_constraint c
    WHERE c.conrelid = to_regclass('public.import_upload') AND c.conname = 'import_upload_kind_check'
      AND c.contype = 'c' AND c.convalidated
      AND regexp_replace(regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\s+', ' ', 'g'),
              '\(\(ARRAY\[([^]]*)\]\)::text\[\]\)', '(ARRAY[\1])', 'g'),
              '\((''[^'']*''::character varying)\)::text', '\1', 'g')
          = $d$CHECK (((kind)::text = ANY (ARRAY['IMPORT'::character varying, 'CONTRACT_DOCUMENT'::character varying, 'REGISTRATION_EVIDENCE'::character varying, 'PROPERTY_PHOTO'::character varying])))$d$
)
AND EXISTS (
    SELECT FROM pg_proc p
    WHERE p.oid = to_regprocedure('public.sairo_stored_file_in_use(text)')
      AND p.prosecdef AND p.provolatile = 's' AND p.prorettype = 'boolean'::regtype
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
      AND p.proowner = (SELECT relowner FROM pg_class WHERE oid = to_regclass('public.property_photo'))
      AND md5(btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))) = '2584bf7664b26928bbdf38c068dd200b'
      AND NOT EXISTS (
          SELECT FROM aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) AS acl
          WHERE acl.grantee = 0)
)
AND NOT EXISTS (
    SELECT FROM (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) AS roles(role_name)
    WHERE NOT has_function_privilege(roles.role_name,
        to_regprocedure('public.sairo_stored_file_in_use(text)'), 'EXECUTE')
)
AND NOT EXISTS (
    SELECT FROM (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) AS roles(role_name)
    CROSS JOIN unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE']) AS privilege
    WHERE NOT has_table_privilege(roles.role_name, to_regclass('public.deletion_pending_object'), privilege)
);
