-- split-migration: V178__validate_task_view_kind.sql
-- split-steps: none
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT (SELECT count(*) = 1 AND bool_and(success AND script = 'V178__validate_task_view_kind.sql')
        FROM public.flyway_schema_history WHERE version = '178')
AND EXISTS (
    SELECT FROM pg_constraint c
    WHERE c.conrelid = to_regclass('public.task') AND c.conname = 'task_view_kind_check'
      AND c.contype = 'c' AND c.convalidated
);
