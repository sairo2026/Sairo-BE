-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V146 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.work_edit_event IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.work_edit_event) THEN
        RAISE EXCEPTION 'V146 edit history exists, preserve the schema';
    END IF;
END $$;
DROP TABLE public.work_edit_event;
COMMIT;
