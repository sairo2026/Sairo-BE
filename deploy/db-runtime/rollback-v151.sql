BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V151 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.customer, public.property, public.contract, public.visit_coordination,
    public.customer_merge_log, public.recent_record, public.view_preference IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.recent_record) OR EXISTS (SELECT FROM public.view_preference) THEN
        RAISE EXCEPTION 'V151 personal records exist, preserve the schema';
    END IF;
END $$;
DROP TRIGGER customer_recent_record_cleanup ON public.customer;
DROP TRIGGER property_recent_record_cleanup ON public.property;
DROP TRIGGER contract_recent_record_cleanup ON public.contract;
DROP TRIGGER visit_coordination_recent_record_cleanup ON public.visit_coordination;
DROP TRIGGER customer_merge_log_recent_record_cleanup ON public.customer_merge_log;
DROP FUNCTION public.sairo_recent_record_cleanup();
DROP FUNCTION public.sairo_recent_record_merge_cleanup();
DROP TABLE public.recent_record, public.view_preference;
DROP INDEX IF EXISTS public.ix_contract_office_signed_date;
DROP INDEX IF EXISTS public.ix_contract_office_balance_due;
DROP INDEX IF EXISTS public.ix_contract_office_lease_start;
DROP INDEX IF EXISTS public.ix_contract_office_lease_end;
DROP INDEX IF EXISTS public.ix_contract_payment_schedule_date;
DROP INDEX IF EXISTS public.ix_contract_fee_due;
DROP INDEX IF EXISTS public.ix_contract_fee_transaction_fee;
DROP INDEX IF EXISTS public.ix_contract_payment_transaction_schedule;
DROP INDEX IF EXISTS public.ix_visit_schedule_item_coordination;
DROP INDEX IF EXISTS public.ix_customer_office_manager_updated;
DROP INDEX IF EXISTS public.ix_customer_office_manager_archived;
DROP INDEX IF EXISTS public.ix_customer_office_manager_created;
DROP INDEX IF EXISTS public.ix_customer_office_manager_created_archived;
DROP INDEX IF EXISTS public.ix_visit_schedule_item_office_start_scheduled;
DROP INDEX IF EXISTS public.ix_visit_request_office_pending;
DROP INDEX IF EXISTS public.ix_visit_coordination_manager_status;
COMMIT;
