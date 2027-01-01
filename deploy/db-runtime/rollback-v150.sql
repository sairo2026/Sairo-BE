-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V150 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.contract_notice_timing, public.contract_status_history, public.task IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.contract_notice_timing)
        OR EXISTS (SELECT FROM public.contract_status_history WHERE change_origin IS NOT NULL)
        OR EXISTS (SELECT FROM public.task
                   WHERE auto_completed_at IS NOT NULL
                      OR source_type IN ('CONTRACT_INTERIM', 'CONTRACT_MOVE_IN')) THEN
        RAISE EXCEPTION 'V150 contract schedule data exists, preserve the schema';
    END IF;
END $$;

DROP INDEX IF EXISTS public.ix_contract_payment_transaction_schedule;
DROP INDEX public.ix_task_source;
DROP TABLE public.contract_notice_timing RESTRICT;
ALTER TABLE public.contract_status_history
    DROP CONSTRAINT ck_contract_status_history_change_origin,
    DROP COLUMN change_origin;
ALTER TABLE public.task
    DROP CONSTRAINT task_source_type_check,
    ADD CONSTRAINT task_source_type_check CHECK (
        source_type IN ('MANUAL', 'VISIT', 'CONTRACT_BALANCE', 'CONTRACT_MATURITY')),
    DROP COLUMN auto_completed_at;
COMMIT;
