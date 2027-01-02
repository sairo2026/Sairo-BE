-- split-migration: V182__summarize_task_views.sql
-- split-steps: apply
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT (SELECT count(*) = 1 AND bool_and(success AND script = 'V182__summarize_task_views.sql')
        FROM public.flyway_schema_history WHERE version = '182')
AND EXISTS (
    SELECT FROM pg_attribute a
    WHERE a.attrelid = to_regclass('public.task') AND a.attname = 'view_kind' AND NOT a.attisdropped
      AND format_type(a.atttypid, a.atttypmod) = 'character varying(12)'
      AND NOT a.attnotnull AND NOT a.atthasdef
)
AND EXISTS (
    SELECT FROM pg_constraint c
    WHERE c.conrelid = to_regclass('public.task') AND c.conname = 'task_view_kind_check'
      AND regexp_replace(regexp_replace(replace(pg_get_constraintdef(c.oid), ' NOT VALID', ''), '\((''[^'']*''::character varying)\)::text', '\1', 'g'),
    'ANY \(ARRAY\[([^]]*)\]\)', 'ANY ((ARRAY[\1])::text[])', 'g')
          = 'CHECK (((view_kind)::text = ANY ((ARRAY[''PERSONAL''::character varying, ''ASSIGNED''::character varying, ''SHARED''::character varying, ''SHARED_AUTO''::character varying])::text[])))'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('task_view_control', ARRAY['singleton:boolean', 'state:character varying(10)', 'changed_at:timestamp with time zone']),
        ('task_view_count', ARRAY['office_id:bigint', 'view_kind:character varying(12)', 'status:character varying(10)', 'source_type:character varying(20)', 'assignee_membership_id:bigint', 'task_count:bigint']),
        ('task_view_delta', ARRAY['office_id:bigint', 'view_kind:character varying(12)', 'status:character varying(10)', 'source_type:character varying(20)', 'assignee_membership_id:bigint', 'task_delta:bigint']),
        ('task_view_fault', ARRAY['place:character varying(10)', 'error_code:character varying(5)', 'failed_at:timestamp with time zone'])
    ) AS want(relation, columns)
    WHERE want.columns IS DISTINCT FROM (
        SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod)
                         || CASE WHEN a.attnotnull THEN '' ELSE '?' END ORDER BY a.attnum)
        FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attnum > 0 AND NOT a.attisdropped)
)
AND EXISTS (
    SELECT FROM pg_constraint c
    WHERE c.conrelid = to_regclass('public.task_view_count') AND c.contype = 'p'
      AND pg_get_constraintdef(c.oid) = 'PRIMARY KEY (office_id, view_kind, status, source_type, assignee_membership_id)'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_task_office_view_due', 'CREATE INDEX ix_task_office_view_due ON public.task USING btree (office_id, view_kind, status, due_date, due_time, id) INCLUDE (assignee_membership_id, source_type)'),
        ('ix_task_view_pending', 'CREATE INDEX ix_task_view_pending ON public.task USING btree (office_id) WHERE (view_kind IS NULL)')
    ) AS want(name, definition)
    LEFT JOIN pg_index i ON i.indexrelid = to_regclass('public.' || want.name)
    WHERE CASE WHEN i.indexrelid IS NULL
               THEN EXISTS (SELECT FROM public.task_view_control WHERE state = 'READY')
               ELSE pg_get_indexdef(i.indexrelid) <> want.definition
                    OR (NOT (i.indisvalid AND i.indisready)
                        AND EXISTS (SELECT FROM public.task_view_control WHERE state = 'READY')) END
)
AND (SELECT count(*) = 1 AND bool_and(state IN ('EMPTY', 'FILLING', 'READY', 'STALE')) FROM public.task_view_control)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('task', 'task_view_assign', 'sairo_task_view_assign'),
        ('task', 'task_view_inserted', 'sairo_task_view_counted'),
        ('task', 'task_view_updated', 'sairo_task_view_counted'),
        ('task', 'task_view_deleted', 'sairo_task_view_counted'),
        ('task', 'task_view_cleared', 'sairo_task_view_counted'),
        ('work_share', 'work_share_task_view_inserted', 'sairo_task_view_source_changed'),
        ('work_share', 'work_share_task_view_updated', 'sairo_task_view_source_changed'),
        ('work_share', 'work_share_task_view_deleted', 'sairo_task_view_source_changed'),
        ('work_assignment_event', 'work_assignment_event_task_view_inserted', 'sairo_task_view_source_changed'),
        ('work_assignment_event', 'work_assignment_event_task_view_updated', 'sairo_task_view_source_changed'),
        ('work_assignment_event', 'work_assignment_event_task_view_deleted', 'sairo_task_view_source_changed')
    ) AS want(relation, name, function_name)
    FULL JOIN (
        SELECT t.tgrelid::regclass::text AS relation, t.tgname::text AS name, p.proname::text AS function_name
        FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
        WHERE p.pronamespace = 'public'::regnamespace AND p.proname LIKE 'sairo\_task\_view\_%'
          AND NOT t.tgisinternal
          AND t.tgenabled = (SELECT CASE WHEN state IN ('FILLING', 'READY') THEN 'O' ELSE 'D' END::"char" FROM public.task_view_control)
    ) AS found USING (relation, name, function_name)
    WHERE want.relation IS NULL OR found.relation IS NULL
)
AND (
    SELECT count(*) = 11
       AND bool_and(p.proconfig IS NOT DISTINCT FROM ARRAY['search_path=pg_catalog, pg_temp'])
       AND bool_and(p.prosecdef OR p.proname = 'sairo_task_view_kind')
       AND bool_and(NOT has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE'))
       AND bool_and(NOT has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE'))
    FROM pg_proc p
    WHERE p.pronamespace = 'public'::regnamespace AND p.proname LIKE 'sairo\_task\_view\_%'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', ARRAY['task_view_control', 'task_view_count', 'task_view_delta', 'task_view_fault']),
        ('sairo_operator_runtime', ARRAY['task_view_control', 'task_view_fault'])
    ) AS want(role_name, readable)
    CROSS JOIN unnest(ARRAY['task_view_control', 'task_view_count', 'task_view_delta', 'task_view_fault']) AS relation
    CROSS JOIN unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER', 'MAINTAIN']) AS privilege
    WHERE has_table_privilege(want.role_name, 'public.' || relation, privilege)
          IS DISTINCT FROM (privilege = 'SELECT' AND relation = ANY (want.readable))
)
AND NOT EXISTS (
    SELECT FROM public.task t CROSS JOIN public.task_view_control c
    WHERE (c.state = 'READY' AND t.view_kind IS NULL AND NOT EXISTS (SELECT FROM public.task_view_fault)) OR (c.state = 'EMPTY' AND t.view_kind IS NOT NULL)
)
AND NOT EXISTS (
    SELECT FROM (
        SELECT office_id, view_kind, status, source_type, assignee_membership_id, count(*) AS n
        FROM public.task WHERE view_kind IS NOT NULL GROUP BY 1, 2, 3, 4, 5
    ) actual
    FULL JOIN (
        SELECT office_id, view_kind, status, source_type, assignee_membership_id, sum(n) AS n
        FROM (
            SELECT office_id, view_kind, status, source_type, assignee_membership_id, task_count AS n
            FROM public.task_view_count
            UNION ALL
            SELECT office_id, view_kind, status, source_type, assignee_membership_id, task_delta
            FROM public.task_view_delta
        ) merged GROUP BY 1, 2, 3, 4, 5
    ) stored USING (office_id, view_kind, status, source_type, assignee_membership_id)
    WHERE coalesce(actual.n, 0) <> coalesce(stored.n, 0)
      AND EXISTS (SELECT FROM public.task_view_control WHERE state <> 'STALE')
      AND NOT EXISTS (SELECT FROM public.task_view_fault)
);
