-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V171 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.property_activation IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.property_activation) THEN
        RAISE EXCEPTION 'V171 activation history exists, preserve the schema';
    END IF;
END $$;
ALTER TABLE public.bulk_job DROP COLUMN activation_id, DROP COLUMN reason_counts;
ALTER TABLE public.bulk_job_item DROP COLUMN address, DROP COLUMN duplicate_override_reason,
    DROP COLUMN import_link_id, DROP COLUMN undo_result, DROP COLUMN undo_reason;
DROP TABLE public.property_activation_file;
DROP TABLE public.property_activation;
COMMIT;
