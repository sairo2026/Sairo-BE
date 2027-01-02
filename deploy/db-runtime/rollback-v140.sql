-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V140 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.import_batch IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.import_batch
               WHERE status = 'EXECUTING' AND run_heartbeat_at IS NOT NULL) THEN
        RAISE EXCEPTION 'V140 running import exists, preserve the schema';
    END IF;
END $$;

ALTER TABLE public.import_batch
    DROP COLUMN run_heartbeat_at,
    DROP COLUMN run_membership_id,
    DROP COLUMN run_managing_membership_id,
    DROP COLUMN run_mapping_version_id,
    DROP COLUMN run_attempts,
    DROP COLUMN run_generation;
COMMIT;
