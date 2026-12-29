SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '162'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('import_upload', 'kind', 'character varying(30)', true),
        ('import_upload', 'subject_id', 'bigint', false),
        ('import_upload', 'user_id', 'bigint', false),
        ('import_upload', 'office_id', 'bigint', false),
        ('import_upload', 'membership_id', 'bigint', false),
        ('import_upload', 'session_id', 'bigint', false),
        ('import_upload', 'target_type', 'character varying(10)', false)
    ) AS want(relation, name, type, required)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND format_type(a.atttypid, a.atttypmod) = want.type
          AND a.attnotnull = want.required)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_import_upload_document_open', 'CREATE INDEX ix_import_upload_document_open ON public.import_upload USING btree (user_id, id DESC) WHERE (((kind)::text <> ''IMPORT''::text) AND ((status)::text = ''UPLOADING''::text))')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
