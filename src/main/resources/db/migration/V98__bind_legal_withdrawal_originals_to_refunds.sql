CREATE TABLE billing_withdrawal_original (
    id UUID PRIMARY KEY,
    refund_id BIGINT NOT NULL REFERENCES billing_legal_withdrawal_case(refund_id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('RECEIPT','DECISION','CALENDAR')),
    source TEXT NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL CHECK (recorded_at >= occurred_at),
    recorded_by BIGINT NOT NULL REFERENCES operator_account(id),
    digest CHAR(64) NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    encrypted_original TEXT,
    retention_class TEXT NOT NULL CHECK (retention_class IN ('TRANSACTION','COMPLAINT','BUSINESS_DOCUMENTED')),
    retention_due_at TIMESTAMPTZ NOT NULL CHECK (retention_due_at > occurred_at),
    revoked_at TIMESTAMPTZ CHECK (revoked_at >= recorded_at),
    purged_at TIMESTAMPTZ CHECK (purged_at >= recorded_at),
    UNIQUE (refund_id, kind, source, occurred_at, digest),
    CHECK ((purged_at IS NULL) = (encrypted_original IS NOT NULL)),
    CHECK (
        (kind = 'RECEIPT' AND source IN ('APP_RECEIPT','WRITTEN_EXTRACT','SUPPORT_EXTRACT'))
        OR (kind = 'DECISION' AND source = 'SERVICE_AMOUNT_SNAPSHOT')
        OR (kind = 'CALENDAR' AND source = 'APPROVED_CALENDAR_VERSION'))
);

CREATE INDEX ix_billing_withdrawal_original_purge
    ON billing_withdrawal_original (retention_due_at, id) WHERE purged_at IS NULL;

CREATE TABLE billing_withdrawal_original_hold (
    original_id UUID PRIMARY KEY REFERENCES billing_withdrawal_original(id) ON DELETE CASCADE,
    operator_id BIGINT NOT NULL REFERENCES operator_account(id),
    reason TEXT NOT NULL CHECK (reason IN ('LEGAL_DISPUTE','REGULATORY_REQUEST')),
    reviewed_at TIMESTAMPTZ NOT NULL,
    hold_until TIMESTAMPTZ NOT NULL CHECK (
        hold_until > reviewed_at AND hold_until <= reviewed_at + interval '2160 hours')
);

CREATE TABLE billing_withdrawal_original_review (
    determination_id BIGINT NOT NULL REFERENCES billing_legal_withdrawal_evidence(id) ON DELETE CASCADE,
    operator_id BIGINT NOT NULL REFERENCES operator_account(id),
    evidence_digest CHAR(64) NOT NULL CHECK (evidence_digest ~ '^[0-9a-f]{64}$'),
    reviewed_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (determination_id, operator_id)
);
