CREATE TABLE application_mail_feedback (
    id uuid PRIMARY KEY,
    recipient_hash char(64) NOT NULL CHECK (recipient_hash ~ '^[0-9a-f]{64}$'),
    provider_message_hash char(64) UNIQUE CHECK (provider_message_hash ~ '^[0-9a-f]{64}$'),
    event_code varchar(80) NOT NULL CHECK (event_code ~ '^[A-Z][A-Z0-9_]{0,79}$'),
    delivery_id bigint REFERENCES notification_delivery(id) ON DELETE SET NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    outcome smallint NOT NULL CHECK (outcome BETWEEN 0 AND 7)
);

CREATE INDEX ix_application_mail_feedback_created ON application_mail_feedback(created_at);
CREATE INDEX ix_application_mail_feedback_delivery ON application_mail_feedback(delivery_id)
    WHERE delivery_id IS NOT NULL;

CREATE TABLE application_mail_suppression (
    recipient_hash char(64) PRIMARY KEY CHECK (recipient_hash ~ '^[0-9a-f]{64}$'),
    outcome smallint NOT NULL CHECK (outcome IN (6, 7)),
    expires_at timestamptz NOT NULL
);

CREATE INDEX ix_application_mail_suppression_expires ON application_mail_suppression(expires_at);
