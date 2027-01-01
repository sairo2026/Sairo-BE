BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V165 reversal requires the isolated smoke database';
    END IF;
END $$;

DROP INDEX public.ix_contract_list_manager_created;
COMMIT;
