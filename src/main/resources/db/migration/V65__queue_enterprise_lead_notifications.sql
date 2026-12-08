CREATE TABLE enterprise_lead_notification (
    lead_id BIGINT PRIMARY KEY REFERENCES enterprise_lead(id) ON DELETE CASCADE,
    recipient VARCHAR(254) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    retry_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    attempt_count INT NOT NULL DEFAULT 0 CHECK (attempt_count BETWEEN 0 AND 8),
    sent_at TIMESTAMPTZ
);

CREATE INDEX ix_enterprise_lead_notification_due
    ON enterprise_lead_notification (retry_at, lead_id) WHERE sent_at IS NULL;

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_member_runtime') THEN
        GRANT INSERT ON enterprise_lead_notification TO sairo_member_runtime;
    END IF;
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_operator_runtime') THEN
        GRANT SELECT, UPDATE ON enterprise_lead_notification TO sairo_operator_runtime;
    END IF;
END $$;
