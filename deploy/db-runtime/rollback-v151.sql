-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V151 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.recent_record, public.view_preference IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.recent_record) OR EXISTS (SELECT FROM public.view_preference) THEN
        RAISE EXCEPTION 'V151 personal records exist, preserve the schema';
    END IF;
END $$;
DROP TABLE public.recent_record, public.view_preference;
DROP INDEX public.ix_contract_office_signed_date;
DROP INDEX public.ix_contract_office_balance_due;
DROP INDEX public.ix_contract_office_lease_start;
DROP INDEX public.ix_contract_office_lease_end;
DROP INDEX public.ix_contract_payment_schedule_date;
DROP INDEX public.ix_contract_fee_due;
DROP INDEX public.ix_contract_fee_transaction_fee;
DROP INDEX public.ix_contract_payment_transaction_schedule;
DROP INDEX public.ix_visit_schedule_item_coordination;
DROP INDEX public.ix_customer_office_manager_updated;
DROP INDEX public.ix_customer_office_manager_archived;
COMMIT;
