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
AND (SELECT count(*) FROM pg_constraint
     WHERE convalidated AND contype = 'c' AND (conrelid::regclass::text, conname) IN (
        ('task', 'task_task_kind_check'),
        ('task', 'task_importance_check'),
        ('customer_consultation', 'customer_consultation_contact_method_check'),
        ('customer_consultation_revision', 'customer_consultation_revision_previous_contact_method_check'))) = 4
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('task', 'task_kind'),
        ('task', 'importance'),
        ('customer_consultation', 'contact_method'),
        ('customer_consultation_revision', 'previous_contact_method')
    ) AS want(relation, name)
    WHERE NOT (has_column_privilege('sairo_member_runtime', 'public.' || want.relation, want.name, 'SELECT')
               AND has_column_privilege('sairo_member_runtime', 'public.' || want.relation, want.name, 'INSERT'))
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
