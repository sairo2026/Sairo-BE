CREATE TABLE operator_trusted_device (
    id uuid PRIMARY KEY,
    operator_account_id bigint NOT NULL REFERENCES operator_account (id),
    label varchar(80) NOT NULL,
    user_agent_hash varchar(64) NOT NULL,
    created_at timestamptz NOT NULL,
    last_active_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    CHECK (created_at <= last_active_at AND last_active_at < expires_at)
);

CREATE INDEX operator_trusted_device_owner_idx
    ON operator_trusted_device (operator_account_id, created_at DESC);
CREATE INDEX operator_trusted_device_expiry_idx ON operator_trusted_device (expires_at);

CREATE TABLE operator_trusted_refresh_token (
    token_hash varchar(64) PRIMARY KEY,
    device_id uuid NOT NULL REFERENCES operator_trusted_device (id) ON DELETE CASCADE,
    consumed_at timestamptz
);

CREATE INDEX operator_trusted_refresh_device_idx ON operator_trusted_refresh_token (device_id);
CREATE UNIQUE INDEX operator_trusted_refresh_current_idx
    ON operator_trusted_refresh_token (device_id) WHERE consumed_at IS NULL;
