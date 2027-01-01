\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.work_calendar_and_customer_manager.v151', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('ix_contract_office_signed_date', 'ix_contract_office_balance_due', 'ix_contract_office_lease_start', 'ix_contract_office_lease_end', 'ix_contract_payment_schedule_date', 'ix_contract_fee_due', 'ix_contract_fee_transaction_fee', 'ix_contract_payment_transaction_schedule', 'ix_visit_schedule_item_coordination', 'ix_customer_office_manager_updated', 'ix_customer_office_manager_archived', 'ix_customer_office_manager_created', 'ix_customer_office_manager_created_archived', 'ix_visit_schedule_item_office_start_scheduled', 'ix_visit_schedule_item_office_start_open', 'ix_visit_request_office_pending')
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_office_signed_date ON public.contract (office_id, signed_date) WHERE signed_date IS NOT NULL AND duplicate_excluded_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_office_balance_due ON public.contract (office_id, balance_due_date) WHERE balance_due_date IS NOT NULL AND duplicate_excluded_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_office_lease_start ON public.contract (office_id, lease_start_date) WHERE lease_start_date IS NOT NULL AND duplicate_excluded_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_office_lease_end ON public.contract (office_id, lease_end_date) WHERE lease_end_date IS NOT NULL AND duplicate_excluded_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_payment_schedule_date ON public.contract_payment_schedule (scheduled_date) INCLUDE (contract_id) WHERE scheduled_date IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_fee_due ON public.contract_fee (due_at) INCLUDE (contract_id) WHERE due_at IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_fee_transaction_fee ON public.contract_fee_transaction (fee_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_payment_transaction_schedule ON public.contract_payment_transaction (schedule_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_schedule_item_coordination ON public.visit_schedule_item (coordination_id, id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_manager_updated ON public.customer (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE deleted_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_manager_archived ON public.customer (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE deleted_at IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_manager_created ON public.customer (office_id, managing_membership_id, created_at DESC, id DESC) WHERE deleted_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_manager_created_archived ON public.customer (office_id, managing_membership_id, created_at DESC, id DESC) WHERE deleted_at IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_schedule_item_office_start_scheduled ON public.visit_schedule_item (office_id, scheduled_start_at, id) INCLUDE (coordination_id) WHERE result = 'SCHEDULED';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_schedule_item_office_start_open ON public.visit_schedule_item (office_id, scheduled_start_at, id) INCLUDE (coordination_id) WHERE result <> 'CANCELLED';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_request_office_pending ON public.visit_request (applicant_office_id, submitted_at, id) WHERE status = 'PENDING';

SELECT pg_advisory_unlock(hashtextextended('sairo.work_calendar_and_customer_manager.v151', 0));
