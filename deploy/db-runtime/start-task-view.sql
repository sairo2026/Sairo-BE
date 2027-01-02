\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '30min';
SELECT pg_advisory_lock(hashtextextended('sairo.task_view', 0));

DO $$
DECLARE
    cursor_id bigint;
    failures integer := 0;
BEGIN
    LOOP
        SET LOCAL lock_timeout = '3s';
        BEGIN
            cursor_id := public.sairo_task_view_clear(cursor_id, 500);
            failures := 0;
        EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
            failures := failures + 1;
            IF failures > 20 THEN
                RAISE;
            END IF;
        END;
        COMMIT;
        EXIT WHEN failures = 0 AND cursor_id IS NULL;
        PERFORM pg_sleep(0.025);
    END LOOP;
END;
$$;

SELECT public.sairo_task_view_switch(true);

DO $$
DECLARE
    cursor_id bigint;
    failures integer := 0;
BEGIN
    LOOP
        SET LOCAL lock_timeout = '3s';
        BEGIN
            cursor_id := public.sairo_task_view_backfill(cursor_id, 500);
            failures := 0;
        EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
            failures := failures + 1;
            IF failures > 20 THEN
                RAISE;
            END IF;
        END;
        COMMIT;
        EXIT WHEN failures = 0 AND cursor_id IS NULL;
        PERFORM pg_sleep(0.025);
    END LOOP;
END;
$$;

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM (VALUES
            ('ix_task_office_view_due', 'CREATE INDEX ix_task_office_view_due ON public.task USING btree (office_id, view_kind, status, due_date, due_time, id) INCLUDE (assignee_membership_id, source_type)'),
            ('ix_task_view_pending', 'CREATE INDEX ix_task_view_pending ON public.task USING btree (office_id) WHERE (view_kind IS NULL)')
        ) AS want(name, definition)
        JOIN pg_index i ON i.indexrelid = to_regclass('public.' || want.name)
        WHERE pg_get_indexdef(i.indexrelid) <> want.definition) THEN
        RAISE EXCEPTION 'a task view index has an unexpected definition';
    END IF;
END $$;

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace AND NOT i.indisvalid
  AND c.relname IN ('ix_task_office_view_due', 'ix_task_view_pending')
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_office_view_due ON public.task (office_id, view_kind, status, due_date, due_time, id) INCLUDE (assignee_membership_id, source_type);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_view_pending ON public.task (office_id) WHERE view_kind IS NULL;

SELECT public.sairo_task_view_compact(true);
VACUUM (ANALYZE) public.task;
VACUUM (ANALYZE) public.task_view_count, public.task_view_delta;
SELECT public.sairo_task_view_finish();
