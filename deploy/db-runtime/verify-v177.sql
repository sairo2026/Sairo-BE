-- split-migration: V177__allow_support_attachment_part_upload.sql
-- split-steps: apply
-- split-rollback: yes

SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '177')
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
        ('import_upload', 'INSERT', true),
        ('import_upload', 'UPDATE', false),
        ('import_upload_part', 'INSERT', true),
        ('import_upload_part', 'UPDATE', false)
    ) AS want(relation, privilege, allowed)
    WHERE has_table_privilege('sairo_operator_runtime', 'public.' || want.relation, want.privilege)
          IS DISTINCT FROM want.allowed
)
AND has_sequence_privilege('sairo_operator_runtime', 'public.import_upload_id_seq', 'USAGE')
AND NOT has_sequence_privilege('sairo_operator_runtime', 'public.import_upload_id_seq', 'SELECT, UPDATE');
