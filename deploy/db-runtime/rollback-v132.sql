-- Isolated reversal drill only. Never erase an employee's permission history.
-- Flyway history and the deployment coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V132 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.import_permission_event IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.import_permission_event) THEN
        RAISE EXCEPTION 'V132 permission history exists, preserve the schema';
    END IF;
END $$;

DROP TABLE public.import_permission_event RESTRICT;
COMMIT;
