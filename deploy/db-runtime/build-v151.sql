\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.work_calendar_and_customer_manager.v151', 0));

DO $$
DECLARE
    unexpected text;
BEGIN
    SELECT string_agg(want.name, ', ') INTO unexpected
    FROM (VALUES
            ('ix_contract_office_signed_date', 'CREATE INDEX ix_contract_office_signed_date ON public.contract USING btree (office_id, signed_date) WHERE ((signed_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
            ('ix_contract_office_balance_due', 'CREATE INDEX ix_contract_office_balance_due ON public.contract USING btree (office_id, balance_due_date) WHERE ((balance_due_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
            ('ix_contract_office_lease_start', 'CREATE INDEX ix_contract_office_lease_start ON public.contract USING btree (office_id, lease_start_date) WHERE ((lease_start_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
            ('ix_contract_office_lease_end', 'CREATE INDEX ix_contract_office_lease_end ON public.contract USING btree (office_id, lease_end_date) WHERE ((lease_end_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
            ('ix_contract_payment_schedule_date', 'CREATE INDEX ix_contract_payment_schedule_date ON public.contract_payment_schedule USING btree (scheduled_date) INCLUDE (contract_id) WHERE (scheduled_date IS NOT NULL)'),
            ('ix_contract_fee_due', 'CREATE INDEX ix_contract_fee_due ON public.contract_fee USING btree (due_at) INCLUDE (contract_id) WHERE (due_at IS NOT NULL)'),
            ('ix_contract_fee_transaction_fee', 'CREATE INDEX ix_contract_fee_transaction_fee ON public.contract_fee_transaction USING btree (fee_id)'),
            ('ix_contract_payment_transaction_schedule', 'CREATE INDEX ix_contract_payment_transaction_schedule ON public.contract_payment_transaction USING btree (schedule_id)'),
            ('ix_visit_schedule_item_coordination', 'CREATE INDEX ix_visit_schedule_item_coordination ON public.visit_schedule_item USING btree (coordination_id, id)'),
            ('ix_customer_office_manager_updated', 'CREATE INDEX ix_customer_office_manager_updated ON public.customer USING btree (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE (deleted_at IS NULL)'),
            ('ix_customer_office_manager_archived', 'CREATE INDEX ix_customer_office_manager_archived ON public.customer USING btree (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)'),
            ('ix_customer_office_manager_created', 'CREATE INDEX ix_customer_office_manager_created ON public.customer USING btree (office_id, managing_membership_id, created_at DESC, id DESC) WHERE (deleted_at IS NULL)'),
            ('ix_customer_office_manager_created_archived', 'CREATE INDEX ix_customer_office_manager_created_archived ON public.customer USING btree (office_id, managing_membership_id, created_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)'),
            ('ix_visit_schedule_item_office_start_scheduled', 'CREATE INDEX ix_visit_schedule_item_office_start_scheduled ON public.visit_schedule_item USING btree (office_id, scheduled_start_at, id) INCLUDE (coordination_id) WHERE ((result)::text = ''SCHEDULED''::text)'),
            ('ix_visit_request_office_pending', 'CREATE INDEX ix_visit_request_office_pending ON public.visit_request USING btree (applicant_office_id, submitted_at, id) WHERE ((status)::text = ''PENDING''::text)'),
            ('ix_visit_coordination_manager_status', 'CREATE INDEX ix_visit_coordination_manager_status ON public.visit_coordination USING btree (office_id, manager_membership_id, status, created_at, id)')
         ) want(name, definition)
    WHERE to_regclass('public.' || want.name) IS NOT NULL
      AND NOT EXISTS (
          SELECT FROM pg_index i
          WHERE i.indexrelid = to_regclass('public.' || want.name)
            AND pg_get_indexdef(i.indexrelid) = want.definition);
    IF unexpected IS NOT NULL THEN
        RAISE EXCEPTION 'V151 index name belongs to another index: %', unexpected;
    END IF;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || want.name
FROM (VALUES
            ('ix_contract_office_signed_date', 'CREATE INDEX ix_contract_office_signed_date ON public.contract USING btree (office_id, signed_date) WHERE ((signed_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
            ('ix_contract_office_balance_due', 'CREATE INDEX ix_contract_office_balance_due ON public.contract USING btree (office_id, balance_due_date) WHERE ((balance_due_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
            ('ix_contract_office_lease_start', 'CREATE INDEX ix_contract_office_lease_start ON public.contract USING btree (office_id, lease_start_date) WHERE ((lease_start_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
            ('ix_contract_office_lease_end', 'CREATE INDEX ix_contract_office_lease_end ON public.contract USING btree (office_id, lease_end_date) WHERE ((lease_end_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
            ('ix_contract_payment_schedule_date', 'CREATE INDEX ix_contract_payment_schedule_date ON public.contract_payment_schedule USING btree (scheduled_date) INCLUDE (contract_id) WHERE (scheduled_date IS NOT NULL)'),
            ('ix_contract_fee_due', 'CREATE INDEX ix_contract_fee_due ON public.contract_fee USING btree (due_at) INCLUDE (contract_id) WHERE (due_at IS NOT NULL)'),
            ('ix_contract_fee_transaction_fee', 'CREATE INDEX ix_contract_fee_transaction_fee ON public.contract_fee_transaction USING btree (fee_id)'),
            ('ix_contract_payment_transaction_schedule', 'CREATE INDEX ix_contract_payment_transaction_schedule ON public.contract_payment_transaction USING btree (schedule_id)'),
            ('ix_visit_schedule_item_coordination', 'CREATE INDEX ix_visit_schedule_item_coordination ON public.visit_schedule_item USING btree (coordination_id, id)'),
            ('ix_customer_office_manager_updated', 'CREATE INDEX ix_customer_office_manager_updated ON public.customer USING btree (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE (deleted_at IS NULL)'),
            ('ix_customer_office_manager_archived', 'CREATE INDEX ix_customer_office_manager_archived ON public.customer USING btree (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)'),
            ('ix_customer_office_manager_created', 'CREATE INDEX ix_customer_office_manager_created ON public.customer USING btree (office_id, managing_membership_id, created_at DESC, id DESC) WHERE (deleted_at IS NULL)'),
            ('ix_customer_office_manager_created_archived', 'CREATE INDEX ix_customer_office_manager_created_archived ON public.customer USING btree (office_id, managing_membership_id, created_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)'),
            ('ix_visit_schedule_item_office_start_scheduled', 'CREATE INDEX ix_visit_schedule_item_office_start_scheduled ON public.visit_schedule_item USING btree (office_id, scheduled_start_at, id) INCLUDE (coordination_id) WHERE ((result)::text = ''SCHEDULED''::text)'),
            ('ix_visit_request_office_pending', 'CREATE INDEX ix_visit_request_office_pending ON public.visit_request USING btree (applicant_office_id, submitted_at, id) WHERE ((status)::text = ''PENDING''::text)'),
            ('ix_visit_coordination_manager_status', 'CREATE INDEX ix_visit_coordination_manager_status ON public.visit_coordination USING btree (office_id, manager_membership_id, status, created_at, id)')
     ) want(name, definition)
JOIN pg_index i ON i.indexrelid = to_regclass('public.' || want.name)
               AND pg_get_indexdef(i.indexrelid) = want.definition
WHERE NOT i.indisvalid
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
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_request_office_pending ON public.visit_request (applicant_office_id, submitted_at, id) WHERE status = 'PENDING';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_coordination_manager_status ON public.visit_coordination (office_id, manager_membership_id, status, created_at, id);

SELECT pg_advisory_unlock(hashtextextended('sairo.work_calendar_and_customer_manager.v151', 0));
