-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V165 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.contract_checklist_setting, public.contract_checklist_record IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.contract_checklist_setting)
        OR EXISTS (SELECT FROM public.contract_checklist_record) THEN
        RAISE EXCEPTION 'V165 contract checklist data exists, preserve the schema';
    END IF;
END $$;

DROP INDEX public.ix_contract_list_manager_created;
DROP TABLE public.contract_checklist_record RESTRICT;
DROP TABLE public.contract_checklist_setting RESTRICT;
COMMIT;
