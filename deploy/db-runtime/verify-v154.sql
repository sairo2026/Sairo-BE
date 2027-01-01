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
          AND c.convalidated
          AND regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\((''[^'']*''::character varying)\)::text', '\1', 'g'),
    'ANY \(ARRAY\[([^]]*)\]\)', 'ANY ((ARRAY[\1])::text[])', 'g') = want.definition)
)
AND NOT EXISTS (
    SELECT FROM pg_constraint c
    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
    WHERE (a.attrelid, a.attname) IN (
        (to_regclass('public.task'), 'task_kind'),
        (to_regclass('public.task'), 'importance'),
        (to_regclass('public.customer_consultation'), 'contact_method'),
        (to_regclass('public.customer_consultation_revision'), 'previous_contact_method'))
      AND c.contype <> 'n'
      AND (c.conrelid, c.conname) NOT IN (
        (to_regclass('public.task'), 'task_task_kind_check'),
        (to_regclass('public.task'), 'task_importance_check'),
        (to_regclass('public.customer_consultation'), 'customer_consultation_contact_method_check'),
        (to_regclass('public.customer_consultation_revision'), 'customer_consultation_revision_previous_contact_method_check'))
)
AND NOT EXISTS (
    SELECT FROM pg_index i
    JOIN pg_attribute a ON a.attrelid = i.indrelid AND (a.attnum = ANY (i.indkey) OR EXISTS (
        SELECT FROM pg_depend d
        WHERE d.classid = 'pg_class'::regclass AND d.objid = i.indexrelid
          AND d.refclassid = 'pg_class'::regclass AND d.refobjid = i.indrelid
          AND d.refobjsubid = a.attnum))
    WHERE (i.indisunique OR i.indisexclusion) AND (a.attrelid, a.attname) IN (
        (to_regclass('public.task'), 'task_kind'),
        (to_regclass('public.task'), 'importance'),
        (to_regclass('public.customer_consultation'), 'contact_method'),
        (to_regclass('public.customer_consultation_revision'), 'previous_contact_method'))
)
AND NOT EXISTS (
    SELECT FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) AS role_name
    CROSS JOIN unnest(ARRAY[to_regclass('public.task'), to_regclass('public.customer_consultation'), to_regclass('public.customer_consultation_revision')]) AS relation
    WHERE EXISTS (
        SELECT FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER', 'MAINTAIN']) AS privilege
        WHERE has_table_privilege(role_name, relation, privilege)
              IS DISTINCT FROM (privilege IN ('SELECT', 'INSERT', 'UPDATE', 'DELETE')))
       OR EXISTS (
        SELECT FROM pg_attribute a
        CROSS JOIN unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'REFERENCES']) AS privilege
        WHERE a.attrelid = relation AND a.attnum > 0 AND NOT a.attisdropped
          AND has_column_privilege(role_name, a.attrelid, a.attnum, privilege)
              IS DISTINCT FROM (privilege IN ('SELECT', 'INSERT', 'UPDATE')))
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE c.oid IN (to_regclass('public.task'), to_regclass('public.customer_consultation'), to_regclass('public.customer_consultation_revision'))
      AND (acl.grantee = 0 OR (acl.is_grantable AND acl.grantee IN (to_regrole('sairo_member_runtime'), to_regrole('sairo_operator_runtime'))))
)
AND NOT EXISTS (
    SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) AS acl
    WHERE a.attrelid IN (to_regclass('public.task'), to_regclass('public.customer_consultation'), to_regclass('public.customer_consultation_revision'))
      AND a.attnum > 0 AND NOT a.attisdropped
      AND (acl.grantee = 0 OR (acl.is_grantable AND acl.grantee IN (to_regrole('sairo_member_runtime'), to_regrole('sairo_operator_runtime'))))
)
AND NOT EXISTS (
    SELECT FROM pg_attribute a
    WHERE a.attacl IS NOT NULL AND (a.attrelid, a.attname) IN (
        (to_regclass('public.task'), 'task_kind'),
        (to_regclass('public.task'), 'importance'),
        (to_regclass('public.customer_consultation'), 'contact_method'),
        (to_regclass('public.customer_consultation_revision'), 'previous_contact_method'))
)
AND EXISTS (
    SELECT FROM pg_proc p
    WHERE p.oid = to_regprocedure('public.sairo_consultation_revision_contact_method()')
      AND NOT p.prosecdef AND p.proacl IS NOT NULL
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
      AND btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g')) = 'BEGIN IF NEW.previous_contact_method IS NULL THEN SELECT c.contact_method INTO NEW.previous_contact_method FROM public.customer_consultation c WHERE c.id = NEW.consultation_id; END IF; RETURN NEW; END;'
      AND NOT EXISTS (SELECT FROM aclexplode(p.proacl) AS acl WHERE acl.grantee = 0)
      AND NOT has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
)
AND EXISTS (
    SELECT FROM pg_trigger t
    WHERE t.tgfoid = to_regprocedure('public.sairo_consultation_revision_contact_method()') AND t.tgenabled = 'O'
      AND pg_get_triggerdef(t.oid) = 'CREATE TRIGGER customer_consultation_revision_contact_method BEFORE INSERT ON public.customer_consultation_revision FOR EACH ROW EXECUTE FUNCTION sairo_consultation_revision_contact_method()'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_task_office_marked_todo', 'CREATE INDEX ix_task_office_marked_todo ON public.task USING btree (office_id, importance, due_date, due_time, id) WHERE (((status)::text = ''TODO''::text) AND (importance <> 2))'),
        ('ix_task_office_recontact_todo', 'CREATE INDEX ix_task_office_recontact_todo ON public.task USING btree (office_id, due_date, due_time NULLS FIRST, id) WHERE (((task_kind)::text = ''RECONTACT''::text) AND ((status)::text = ''TODO''::text))'),
        ('ix_task_assignee_marked_todo', 'CREATE INDEX ix_task_assignee_marked_todo ON public.task USING btree (assignee_membership_id, due_date, due_time NULLS FIRST, id) WHERE (((status)::text = ''TODO''::text) AND ((importance = 1) OR ((task_kind)::text = ''RECONTACT''::text)))'),
        ('ix_task_office_high_todo', 'CREATE INDEX ix_task_office_high_todo ON public.task USING btree (office_id, due_date, due_time NULLS FIRST, id) WHERE (((status)::text = ''TODO''::text) AND (importance = 1))'),
        ('ix_task_assignee_todo', 'CREATE INDEX ix_task_assignee_todo ON public.task USING btree (assignee_membership_id, importance, due_date, due_time, id) WHERE ((status)::text = ''TODO''::text)'),
        ('ix_task_customer_recontact_todo', 'CREATE INDEX ix_task_customer_recontact_todo ON public.task USING btree (related_customer_id, due_date) WHERE (((task_kind)::text = ''RECONTACT''::text) AND ((status)::text = ''TODO''::text))'),
        ('ix_work_share_office_task', 'CREATE INDEX ix_work_share_office_task ON public.work_share USING btree (office_id, target_id) WHERE ((target_type)::text = ''TASK''::text)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
