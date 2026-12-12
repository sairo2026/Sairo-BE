CREATE TABLE guest_email_delivery_feedback (
    id UUID PRIMARY KEY,
    office_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    link_id BIGINT NOT NULL,
    recipient_hash CHAR(64) NOT NULL,
    message_hash CHAR(64) UNIQUE,
    outcome SMALLINT NOT NULL DEFAULT 0 CHECK (outcome BETWEEN 0 AND 7),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (customer_id, office_id) REFERENCES customer (id, office_id) ON DELETE CASCADE
);

CREATE INDEX ix_guest_email_delivery_feedback_created
    ON guest_email_delivery_feedback (created_at, id);
CREATE INDEX ix_guest_email_delivery_feedback_subject
    ON guest_email_delivery_feedback (customer_id, office_id);

CREATE TABLE guest_email_suppression (
    office_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    recipient_hash CHAR(64) NOT NULL,
    cause SMALLINT NOT NULL CHECK (cause IN (6, 7)),
    recorded_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (office_id, customer_id, recipient_hash),
    FOREIGN KEY (customer_id, office_id) REFERENCES customer (id, office_id) ON DELETE CASCADE
);

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_member_runtime') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE
            ON guest_email_delivery_feedback, guest_email_suppression TO sairo_member_runtime;
    END IF;
END;
$$;
