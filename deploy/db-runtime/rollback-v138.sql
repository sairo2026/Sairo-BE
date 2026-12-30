-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V138 reversal requires the isolated smoke database';
    END IF;
END $$;

DROP INDEX public.ix_customer_consultation_revision_consultation;
COMMIT;
