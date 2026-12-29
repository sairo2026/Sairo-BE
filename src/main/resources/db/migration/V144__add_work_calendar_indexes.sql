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
