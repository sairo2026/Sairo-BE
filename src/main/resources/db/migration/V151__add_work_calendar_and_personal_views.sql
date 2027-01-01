SET LOCAL lock_timeout = '3s';

DO $$
DECLARE
    relations text[] := ARRAY[
        'office', 'office_membership', 'customer', 'property', 'contract', 'visit_coordination',
        'customer_merge_log'];
    lead_no integer := 1;
    try_no integer;
    deadline timestamptz := clock_timestamp() + interval '20 seconds';
BEGIN
    LOOP
        BEGIN
            try_no := lead_no;
            EXECUTE format('LOCK TABLE public.%I IN SHARE ROW EXCLUSIVE MODE', relations[lead_no]);
            FOR i IN 1..array_length(relations, 1) LOOP
                CONTINUE WHEN i = lead_no;
                try_no := i;
                EXECUTE format('LOCK TABLE public.%I IN SHARE ROW EXCLUSIVE MODE NOWAIT',
                    relations[i]);
            END LOOP;
            EXIT;
        EXCEPTION WHEN lock_not_available THEN
            IF clock_timestamp() > deadline THEN
                RAISE;
            END IF;
            lead_no := try_no;
            PERFORM pg_sleep(0.1);
        END;
    END LOOP;
END;
$$;

CREATE TABLE recent_record (
    membership_id bigint NOT NULL,
    office_id bigint NOT NULL REFERENCES office(id) ON DELETE CASCADE,
    target_type varchar(10) NOT NULL CHECK (target_type IN ('CUSTOMER', 'PROPERTY', 'CONTRACT', 'VISIT')),
    target_id bigint NOT NULL,
    viewed_at timestamptz NOT NULL,
    PRIMARY KEY (membership_id, target_type, target_id),
    FOREIGN KEY (membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE INDEX ix_recent_record_member_viewed ON recent_record (membership_id, viewed_at DESC);
CREATE INDEX ix_recent_record_target ON recent_record (target_type, target_id);

CREATE TABLE view_preference (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id) ON DELETE CASCADE,
    membership_id bigint NOT NULL,
    view_key varchar(60) NOT NULL,
    value jsonb NOT NULL CHECK (pg_column_size(value) <= 65536),
    updated_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1,
    UNIQUE (membership_id, view_key),
    FOREIGN KEY (membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE FUNCTION public.sairo_recent_record_cleanup() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    DELETE FROM public.recent_record r
    USING old_rows o
    WHERE r.target_type = TG_ARGV[0] AND r.target_id = o.id AND r.office_id = o.office_id;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_recent_record_cleanup() FROM PUBLIC;

CREATE TRIGGER customer_recent_record_cleanup
    AFTER DELETE ON public.customer
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_recent_record_cleanup('CUSTOMER');

CREATE TRIGGER property_recent_record_cleanup
    AFTER DELETE ON public.property
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_recent_record_cleanup('PROPERTY');

CREATE TRIGGER contract_recent_record_cleanup
    AFTER DELETE ON public.contract
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_recent_record_cleanup('CONTRACT');

CREATE TRIGGER visit_coordination_recent_record_cleanup
    AFTER DELETE ON public.visit_coordination
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_recent_record_cleanup('VISIT');

CREATE FUNCTION public.sairo_recent_record_merge_cleanup() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    DELETE FROM public.recent_record r
    USING new_rows n
    WHERE r.target_type = 'CUSTOMER' AND r.target_id = n.merged_customer_id AND r.office_id = n.office_id;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_recent_record_merge_cleanup() FROM PUBLIC;

CREATE TRIGGER customer_merge_log_recent_record_cleanup
    AFTER INSERT ON public.customer_merge_log
    REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_recent_record_merge_cleanup();

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        IF to_regclass('public.ix_contract_office_signed_date') IS NULL THEN
            CREATE INDEX ix_contract_office_signed_date ON contract (office_id, signed_date)
                WHERE signed_date IS NOT NULL AND duplicate_excluded_at IS NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_contract_office_signed_date'::regclass
              AND indrelid = 'public.contract'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_contract_office_signed_date index is not valid';
        END IF;
        IF to_regclass('public.ix_contract_office_balance_due') IS NULL THEN
            CREATE INDEX ix_contract_office_balance_due ON contract (office_id, balance_due_date)
                WHERE balance_due_date IS NOT NULL AND duplicate_excluded_at IS NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_contract_office_balance_due'::regclass
              AND indrelid = 'public.contract'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_contract_office_balance_due index is not valid';
        END IF;
        IF to_regclass('public.ix_contract_office_lease_start') IS NULL THEN
            CREATE INDEX ix_contract_office_lease_start ON contract (office_id, lease_start_date)
                WHERE lease_start_date IS NOT NULL AND duplicate_excluded_at IS NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_contract_office_lease_start'::regclass
              AND indrelid = 'public.contract'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_contract_office_lease_start index is not valid';
        END IF;
        IF to_regclass('public.ix_contract_office_lease_end') IS NULL THEN
            CREATE INDEX ix_contract_office_lease_end ON contract (office_id, lease_end_date)
                WHERE lease_end_date IS NOT NULL AND duplicate_excluded_at IS NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_contract_office_lease_end'::regclass
              AND indrelid = 'public.contract'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_contract_office_lease_end index is not valid';
        END IF;
        IF to_regclass('public.ix_contract_payment_schedule_date') IS NULL THEN
            CREATE INDEX ix_contract_payment_schedule_date ON contract_payment_schedule (scheduled_date)
                INCLUDE (contract_id) WHERE scheduled_date IS NOT NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_contract_payment_schedule_date'::regclass
              AND indrelid = 'public.contract_payment_schedule'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_contract_payment_schedule_date index is not valid';
        END IF;
        IF to_regclass('public.ix_contract_fee_due') IS NULL THEN
            CREATE INDEX ix_contract_fee_due ON contract_fee (due_at)
                INCLUDE (contract_id) WHERE due_at IS NOT NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_contract_fee_due'::regclass
              AND indrelid = 'public.contract_fee'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_contract_fee_due index is not valid';
        END IF;
        IF to_regclass('public.ix_contract_fee_transaction_fee') IS NULL THEN
            CREATE INDEX ix_contract_fee_transaction_fee ON contract_fee_transaction (fee_id);
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_contract_fee_transaction_fee'::regclass
              AND indrelid = 'public.contract_fee_transaction'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_contract_fee_transaction_fee index is not valid';
        END IF;
        IF to_regclass('public.ix_contract_payment_transaction_schedule') IS NULL THEN
            CREATE INDEX ix_contract_payment_transaction_schedule ON contract_payment_transaction (schedule_id);
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_contract_payment_transaction_schedule'::regclass
              AND indrelid = 'public.contract_payment_transaction'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_contract_payment_transaction_schedule index is not valid';
        END IF;
        IF to_regclass('public.ix_visit_schedule_item_coordination') IS NULL THEN
            CREATE INDEX ix_visit_schedule_item_coordination ON visit_schedule_item (coordination_id, id);
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_visit_schedule_item_coordination'::regclass
              AND indrelid = 'public.visit_schedule_item'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_visit_schedule_item_coordination index is not valid';
        END IF;
        IF to_regclass('public.ix_customer_office_manager_updated') IS NULL THEN
            CREATE INDEX ix_customer_office_manager_updated ON customer (office_id, managing_membership_id, updated_at DESC, id DESC)
                WHERE deleted_at IS NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_customer_office_manager_updated'::regclass
              AND indrelid = 'public.customer'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_customer_office_manager_updated index is not valid';
        END IF;
        IF to_regclass('public.ix_customer_office_manager_archived') IS NULL THEN
            CREATE INDEX ix_customer_office_manager_archived ON customer (office_id, managing_membership_id, updated_at DESC, id DESC)
                WHERE deleted_at IS NOT NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_customer_office_manager_archived'::regclass
              AND indrelid = 'public.customer'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_customer_office_manager_archived index is not valid';
        END IF;
        IF to_regclass('public.ix_customer_office_manager_created') IS NULL THEN
            CREATE INDEX ix_customer_office_manager_created ON customer (office_id, managing_membership_id, created_at DESC, id DESC)
                WHERE deleted_at IS NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_customer_office_manager_created'::regclass
              AND indrelid = 'public.customer'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_customer_office_manager_created index is not valid';
        END IF;
        IF to_regclass('public.ix_customer_office_manager_created_archived') IS NULL THEN
            CREATE INDEX ix_customer_office_manager_created_archived ON customer (office_id, managing_membership_id, created_at DESC, id DESC)
                WHERE deleted_at IS NOT NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_customer_office_manager_created_archived'::regclass
              AND indrelid = 'public.customer'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_customer_office_manager_created_archived index is not valid';
        END IF;
        IF to_regclass('public.ix_visit_schedule_item_office_start_scheduled') IS NULL THEN
            CREATE INDEX ix_visit_schedule_item_office_start_scheduled ON visit_schedule_item (office_id, scheduled_start_at, id)
                INCLUDE (coordination_id) WHERE result = 'SCHEDULED';
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_visit_schedule_item_office_start_scheduled'::regclass
              AND indrelid = 'public.visit_schedule_item'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_visit_schedule_item_office_start_scheduled index is not valid';
        END IF;
        IF to_regclass('public.ix_visit_schedule_item_office_start_open') IS NULL THEN
            CREATE INDEX ix_visit_schedule_item_office_start_open ON visit_schedule_item (office_id, scheduled_start_at, id)
                INCLUDE (coordination_id) WHERE result <> 'CANCELLED';
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_visit_schedule_item_office_start_open'::regclass
              AND indrelid = 'public.visit_schedule_item'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_visit_schedule_item_office_start_open index is not valid';
        END IF;
        IF to_regclass('public.ix_visit_request_office_pending') IS NULL THEN
            CREATE INDEX ix_visit_request_office_pending ON visit_request (applicant_office_id, submitted_at, id)
                WHERE status = 'PENDING';
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_visit_request_office_pending'::regclass
              AND indrelid = 'public.visit_request'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_visit_request_office_pending index is not valid';
        END IF;
    END IF;
END;
$$;
