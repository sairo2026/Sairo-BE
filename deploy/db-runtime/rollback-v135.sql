-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V135 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.property IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.property WHERE building_name IS NOT NULL) THEN
        RAISE EXCEPTION 'V135 building name data exists, preserve the schema';
    END IF;
END $$;

ALTER TABLE public.property DROP COLUMN building_name;
COMMIT;
