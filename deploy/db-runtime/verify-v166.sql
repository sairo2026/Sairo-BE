-- split-migration: V166__allow_property_photo_part_upload.sql
-- split-steps: apply build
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
    SELECT FROM pg_index i
    WHERE i.indexrelid = to_regclass('public.ix_property_photo_object_key')
      AND i.indrelid = to_regclass('public.property_photo')
      AND i.indisvalid AND i.indisready AND i.indislive
      AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_property_photo_object_key ON public.property_photo USING btree (object_key)'
)
AND EXISTS (
    SELECT FROM pg_constraint c
    WHERE c.conrelid = to_regclass('public.import_upload') AND c.conname = 'import_upload_kind_check'
      AND c.contype = 'c' AND c.convalidated
      AND regexp_replace(regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\s+', ' ', 'g'),
              '\(\(ARRAY\[([^]]*)\]\)::text\[\]\)', '(ARRAY[\1])', 'g'),
              '\((''[^'']*''::character varying)\)::text', '\1', 'g')
          = CASE WHEN EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '177')
                   AND strpos(pg_get_constraintdef(c.oid), 'OPERATOR_SUPPORT_ATTACHMENT') > 0
              THEN $d$CHECK (((kind)::text = ANY (ARRAY['IMPORT'::character varying, 'CONTRACT_DOCUMENT'::character varying, 'REGISTRATION_EVIDENCE'::character varying, 'PROPERTY_PHOTO'::character varying, 'SUPPORT_ATTACHMENT'::character varying, 'OPERATOR_SUPPORT_ATTACHMENT'::character varying])))$d$
              ELSE $d$CHECK (((kind)::text = ANY (ARRAY['IMPORT'::character varying, 'CONTRACT_DOCUMENT'::character varying, 'REGISTRATION_EVIDENCE'::character varying, 'PROPERTY_PHOTO'::character varying])))$d$ END
)
AND EXISTS (
    SELECT FROM pg_proc p
    WHERE p.oid = to_regprocedure('public.sairo_stored_file_in_use(text)')
      AND p.prosecdef AND p.provolatile = 's' AND p.prorettype = 'boolean'::regtype
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
      AND p.proowner = (SELECT relowner FROM pg_class WHERE oid = to_regclass('public.property_photo'))
      AND md5(btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))) = 'f21d38f1e672ec93a4d8f9db7b7bf5b9'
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
