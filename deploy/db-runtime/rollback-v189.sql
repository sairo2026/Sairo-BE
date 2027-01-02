-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V189 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.work_delegation, public.work_delegation_item, public.open_task IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.work_delegation)
        OR EXISTS (SELECT FROM public.work_delegation_item)
        OR EXISTS (SELECT FROM public.open_task) THEN
        RAISE EXCEPTION 'V189 records exist, preserve the schema';
    END IF;
END $$;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.work_assignment_event WHERE target_type IN ('CONTRACT', 'VISIT')) THEN
        RAISE EXCEPTION 'V189 records exist, preserve the schema';
    END IF;
END $$;
ALTER TABLE public.work_assignment_event
    DROP CONSTRAINT work_assignment_event_target_type_check,
    ADD CONSTRAINT work_assignment_event_target_type_check
        CHECK (target_type IN ('CUSTOMER', 'PROPERTY', 'TASK'));
DROP TABLE public.work_delegation, public.work_delegation_item, public.open_task;
DROP INDEX public.ix_contract_office_manager_open;
DROP INDEX public.ix_property_office_manager_updated;
COMMIT;
