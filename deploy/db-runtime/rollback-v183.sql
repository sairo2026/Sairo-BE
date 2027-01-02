-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V183 reversal requires the isolated smoke database';
    END IF;
END $$;

ALTER TABLE public.task
    DROP CONSTRAINT task_view_kind_check,
    ADD CONSTRAINT task_view_kind_check
        CHECK (view_kind IN ('PERSONAL', 'ASSIGNED', 'SHARED', 'SHARED_AUTO')) NOT VALID;
COMMIT;
