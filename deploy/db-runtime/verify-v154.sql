-- split-migration: V154__add_contact_and_task_importance.sql
-- split-steps: build
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '154')
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('task', 'task_kind', 'character varying(20)', false, ''),
        ('task', 'importance', 'smallint', true, '2'),
        ('customer_consultation', 'contact_method', 'character varying(20)', false, ''),
        ('customer_consultation_revision', 'previous_contact_method', 'character varying(20)', false, '')
    ) AS want(relation, name, type, required, initial)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND format_type(a.atttypid, a.atttypmod) = want.type
          AND a.attnotnull = want.required
          AND coalesce(pg_get_expr(d.adbin, d.adrelid), '') = want.initial)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('task', 'task_task_kind_check', 'CHECK (((task_kind)::text = ANY ((ARRAY[''RECONTACT''::character varying, ''SITE_VISIT''::character varying])::text[])))'),
        ('task', 'task_importance_check', 'CHECK (((importance >= 1) AND (importance <= 3)))'),
        ('customer_consultation', 'customer_consultation_contact_method_check', 'CHECK (((contact_method)::text = ANY ((ARRAY[''PHONE''::character varying, ''SMS''::character varying, ''MESSENGER''::character varying, ''IN_PERSON''::character varying])::text[])))'),
        ('customer_consultation_revision', 'customer_consultation_revision_previous_contact_method_check', 'CHECK (((previous_contact_method)::text = ANY ((ARRAY[''PHONE''::character varying, ''SMS''::character varying, ''MESSENGER''::character varying, ''IN_PERSON''::character varying])::text[])))')
    ) AS want(relation, name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_constraint c
        WHERE c.conrelid = to_regclass('public.' || want.relation) AND c.conname = want.name
          AND c.convalidated AND pg_get_constraintdef(c.oid) = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'task', 'task_kind'),
        ('sairo_member_runtime', 'task', 'importance'),
        ('sairo_member_runtime', 'customer_consultation', 'contact_method'),
        ('sairo_member_runtime', 'customer_consultation_revision', 'previous_contact_method')
    ) AS want(role_name, relation, name)
    CROSS JOIN unnest(ARRAY['SELECT', 'INSERT', 'UPDATE']) AS privilege
    WHERE NOT has_column_privilege(want.role_name, 'public.' || want.relation, want.name, privilege)
)
AND NOT EXISTS (
    SELECT FROM pg_attribute a
    WHERE a.attacl IS NOT NULL AND (a.attrelid, a.attname) IN (
        (to_regclass('public.task'), 'task_kind'),
        (to_regclass('public.task'), 'importance'),
        (to_regclass('public.customer_consultation'), 'contact_method'),
        (to_regclass('public.customer_consultation_revision'), 'previous_contact_method'))
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_task_office_importance_todo', 'CREATE INDEX ix_task_office_importance_todo ON public.task USING btree (office_id, importance, due_date, due_time NULLS FIRST, id) WHERE ((status)::text = ''TODO''::text)'),
        ('ix_task_office_recontact_todo', 'CREATE INDEX ix_task_office_recontact_todo ON public.task USING btree (office_id, due_date, due_time NULLS FIRST, id) WHERE (((task_kind)::text = ''RECONTACT''::text) AND ((status)::text = ''TODO''::text))')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
