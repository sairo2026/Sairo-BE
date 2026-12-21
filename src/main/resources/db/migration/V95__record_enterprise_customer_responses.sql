CREATE TABLE enterprise_lead_response (
    lead_id BIGINT NOT NULL REFERENCES enterprise_lead(id) ON DELETE CASCADE,
    responded_at TIMESTAMPTZ NOT NULL,
    channel VARCHAR(12) NOT NULL CHECK (channel IN ('PHONE', 'EMAIL', 'IN_PERSON')),
    recorded_by_operator_id BIGINT NOT NULL REFERENCES operator_account(id),
    recorded_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (lead_id, responded_at),
    CHECK (responded_at <= recorded_at)
);
