-- split-migration: V180__allow_support_attachment_part_upload.sql
-- split-steps: apply
-- split-rollback: yes

SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '180')
AND EXISTS (
    SELECT FROM pg_constraint c
    WHERE c.conrelid = to_regclass('public.import_upload') AND c.conname = 'import_upload_kind_check'
      AND c.contype = 'c' AND c.convalidated
      AND regexp_replace(regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\s+', ' ', 'g'),
              '\(\(ARRAY\[([^]]*)\]\)::text\[\]\)', '(ARRAY[\1])', 'g'),
              '\((''[^'']*''::character varying)\)::text', '\1', 'g')
          = $d$CHECK (((kind)::text = ANY (ARRAY['IMPORT'::character varying, 'CONTRACT_DOCUMENT'::character varying, 'REGISTRATION_EVIDENCE'::character varying, 'PROPERTY_PHOTO'::character varying, 'SUPPORT_ATTACHMENT'::character varying, 'OPERATOR_SUPPORT_ATTACHMENT'::character varying])))$d$
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('public.sairo_start_operator_attachment_upload(bigint, bigint, text, bigint, text, integer, integer, timestamptz)',
         'bigint', '44943ff8cc7b9a2f3da5a2fa18746ed7'),
        ('public.sairo_add_operator_attachment_part(bigint, integer, text, text, timestamptz)',
         'integer', '0c8d5349c024028e0cace6dbc454e063')
    ) AS want(signature, returned, body)
    WHERE NOT EXISTS (
        SELECT FROM pg_proc p
        WHERE p.oid = to_regprocedure(want.signature)
          AND p.prosecdef AND p.provolatile = 'v' AND p.prorettype = want.returned::regtype
          AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
          AND p.proowner = (SELECT relowner FROM pg_class WHERE oid = to_regclass('public.import_upload'))
          AND md5(btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))) = want.body
          AND NOT EXISTS (
              SELECT FROM aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) AS acl
              WHERE acl.grantee = 0)
    )
       OR NOT has_function_privilege('sairo_operator_runtime', to_regprocedure(want.signature), 'EXECUTE')
       OR has_function_privilege('sairo_member_runtime', to_regprocedure(want.signature), 'EXECUTE')
)
AND NOT EXISTS (
    SELECT FROM (VALUES ('import_upload'), ('import_upload_part')) AS want(relation)
    WHERE has_table_privilege('sairo_operator_runtime', to_regclass('public.' || want.relation), 'INSERT')
);
