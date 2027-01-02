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

SELECT public.sairo_task_view_compact(true);
VACUUM (ANALYZE) public.task;
VACUUM (ANALYZE) public.task_view_count, public.task_view_delta;
