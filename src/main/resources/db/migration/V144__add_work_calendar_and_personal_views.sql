SET LOCAL lock_timeout = '3s';

CREATE INDEX ix_contract_office_signed_date ON contract (office_id, signed_date)
    WHERE signed_date IS NOT NULL AND duplicate_excluded_at IS NULL;
CREATE INDEX ix_contract_office_balance_due ON contract (office_id, balance_due_date)
    WHERE balance_due_date IS NOT NULL AND duplicate_excluded_at IS NULL;
CREATE INDEX ix_contract_office_lease_start ON contract (office_id, lease_start_date)
    WHERE lease_start_date IS NOT NULL AND duplicate_excluded_at IS NULL;
CREATE INDEX ix_contract_office_lease_end ON contract (office_id, lease_end_date)
    WHERE lease_end_date IS NOT NULL AND duplicate_excluded_at IS NULL;
CREATE INDEX ix_contract_payment_schedule_date ON contract_payment_schedule (scheduled_date)
    INCLUDE (contract_id) WHERE scheduled_date IS NOT NULL AND installment_type <> 'BALANCE';
CREATE INDEX ix_contract_fee_due ON contract_fee (due_at) INCLUDE (contract_id)
    WHERE due_at IS NOT NULL;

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

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_customer_office_manager_updated
            ON customer (office_id, managing_membership_id, updated_at DESC, id DESC)
            WHERE deleted_at IS NULL;
    END IF;
END;
$$;
