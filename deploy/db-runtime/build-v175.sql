\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '30min';
SELECT pg_advisory_lock(hashtextextended('sairo.task_view.v175', 0));

DO $$
BEGIN
    IF NOT (SELECT count(*) = 1 AND bool_and(success AND script = 'V175__summarize_task_views.sql')
        FROM public.flyway_schema_history WHERE version = '175') THEN
        RAISE EXCEPTION 'V175 requires its migration';
    END IF;
    IF EXISTS (
        SELECT FROM (VALUES
            ('ix_task_office_view_due', 'CREATE INDEX ix_task_office_view_due ON public.task USING btree (office_id, view_kind, status, due_date, due_time, id) INCLUDE (assignee_membership_id, source_type)'),
            ('ix_task_view_pending', 'CREATE INDEX ix_task_view_pending ON public.task USING btree (office_id) WHERE (view_kind IS NULL)')
        ) AS want(name, definition)
        JOIN pg_index i ON i.indexrelid = to_regclass('public.' || want.name)
        WHERE pg_get_indexdef(i.indexrelid) <> want.definition) THEN
        RAISE EXCEPTION 'V175 index has an unexpected definition';
    END IF;
END $$;

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace AND NOT i.indisvalid
  AND c.relname IN ('ix_task_office_view_due', 'ix_task_view_pending')
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_office_view_due ON public.task (office_id, view_kind, status, due_date, due_time, id) INCLUDE (assignee_membership_id, source_type);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_view_pending ON public.task (office_id) WHERE view_kind IS NULL;
ALTER TABLE public.task VALIDATE CONSTRAINT task_view_kind_check;

DO $$
BEGIN
    IF (SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
        WHERE c.relnamespace = 'public'::regnamespace AND i.indisvalid AND i.indisready
          AND c.relname IN ('ix_task_office_view_due', 'ix_task_view_pending')) <> 2 THEN
        RAISE EXCEPTION 'V175 did not finish with valid indexes';
    END IF;
END $$;

SELECT pg_advisory_unlock(hashtextextended('sairo.task_view.v175', 0));
