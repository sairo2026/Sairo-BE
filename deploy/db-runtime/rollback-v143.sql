-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V143 reversal requires the isolated smoke database';
    END IF;
END $$;

DROP INDEX public.ix_import_record_link_batch;
DROP INDEX public.ix_import_batch_executing;
DROP INDEX public.ix_import_batch_session;
DROP INDEX public.ix_contract_previous;
DROP INDEX public.ix_contract_duplicate_of;
DROP INDEX public.ix_contract_followup_task_contract;
DROP INDEX public.ix_contract_fee_contract;
COMMIT;
