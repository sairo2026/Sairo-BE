CREATE TABLE ad_posting (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id),
    channel_id bigint NOT NULL,
    property_id bigint NOT NULL,
    deal_type varchar(10) NOT NULL CHECK (deal_type IN ('SALE', 'JEONSE', 'MONTHLY')),
    state varchar(10) NOT NULL CHECK (state IN ('READY', 'POSTED', 'WITHDRAWN', 'CANCELLED')),
    attention varchar(10) NOT NULL DEFAULT 'NONE'
        CHECK (attention IN ('NONE', 'FIX', 'TAKE_DOWN')),
    attention_reasons varchar(500) NOT NULL DEFAULT '',
    confirmed_content jsonb NOT NULL,
    confirmed_by_membership_id bigint NOT NULL,
    confirmed_at timestamptz NOT NULL,
    exported_content jsonb,
    exported_at timestamptz,
    live_content jsonb,
    posted_at timestamptz,
    external_url varchar(500),
    external_ref varchar(100),
    withdrawn_at timestamptz,
    withdraw_reason varchar(20) CHECK (withdraw_reason IN ('DEAL_COMPLETED', 'CLIENT_REQUEST',
                                                           'CHANNEL_EXPIRED', 'PROPERTY_CLOSED',
                                                           'OTHER')),
    task_id bigint REFERENCES task(id) ON DELETE SET NULL,
    task_membership_id bigint,
    checked_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    UNIQUE (id, office_id),
    FOREIGN KEY (channel_id, office_id) REFERENCES ad_channel (id, office_id),
    FOREIGN KEY (property_id, office_id) REFERENCES property (id, office_id),
    FOREIGN KEY (confirmed_by_membership_id, office_id) REFERENCES office_membership (id, office_id),
    CHECK ((exported_content IS NULL) = (exported_at IS NULL)),
    CHECK ((live_content IS NULL) = (posted_at IS NULL)),
    CHECK (live_content IS NULL OR exported_content IS NOT NULL),
    CHECK (state <> 'POSTED' OR live_content IS NOT NULL),
    CHECK ((state = 'WITHDRAWN') = (withdrawn_at IS NOT NULL)),
    CHECK ((state = 'WITHDRAWN') = (withdraw_reason IS NOT NULL)),
    CHECK (attention = 'NONE' OR state IN ('READY', 'POSTED'))
);

CREATE UNIQUE INDEX uq_ad_posting_live ON ad_posting (channel_id, property_id, deal_type)
    WHERE state IN ('READY', 'POSTED');
CREATE INDEX ix_ad_posting_office ON ad_posting (office_id, id DESC);
CREATE INDEX ix_ad_posting_office_state ON ad_posting (office_id, state, id DESC);
CREATE INDEX ix_ad_posting_attention ON ad_posting (office_id, attention, id DESC)
    WHERE attention <> 'NONE';
CREATE INDEX ix_ad_posting_channel ON ad_posting (channel_id, id DESC);
CREATE INDEX ix_ad_posting_property ON ad_posting (property_id, id DESC);
CREATE INDEX ix_ad_posting_check ON ad_posting (checked_at, id) WHERE state IN ('READY', 'POSTED');
CREATE INDEX ix_ad_posting_task ON ad_posting (task_id) WHERE task_id IS NOT NULL;

CREATE TABLE ad_posting_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL,
    posting_id bigint NOT NULL,
    action varchar(20) NOT NULL CHECK (action IN ('CONFIRMED', 'RECONFIRMED', 'EXPORTED', 'POSTED',
                                                  'WITHDRAWN', 'CANCELLED', 'AUTO_CANCELLED',
                                                  'NEEDS_FIX', 'NEEDS_TAKE_DOWN', 'RESOLVED')),
    membership_id bigint,
    created_at timestamptz NOT NULL,
    FOREIGN KEY (posting_id, office_id) REFERENCES ad_posting (id, office_id) ON DELETE CASCADE,
    FOREIGN KEY (membership_id, office_id) REFERENCES office_membership (id, office_id)
);
CREATE INDEX ix_ad_posting_event_posting ON ad_posting_event (posting_id, id DESC);

CREATE TABLE ad_inflow (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL,
    posting_id bigint NOT NULL,
    channel_id bigint NOT NULL,
    received_on date NOT NULL,
    customer_id bigint,
    recorded_by_membership_id bigint NOT NULL,
    created_at timestamptz NOT NULL,
    FOREIGN KEY (posting_id, office_id) REFERENCES ad_posting (id, office_id) ON DELETE CASCADE,
    FOREIGN KEY (customer_id, office_id) REFERENCES customer (id, office_id)
        ON DELETE SET NULL (customer_id),
    FOREIGN KEY (recorded_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);
CREATE INDEX ix_ad_inflow_posting ON ad_inflow (posting_id, id DESC);
CREATE INDEX ix_ad_inflow_channel_day ON ad_inflow (channel_id, received_on);
CREATE INDEX ix_ad_inflow_customer ON ad_inflow (customer_id) WHERE customer_id IS NOT NULL;

CREATE TABLE ad_channel_month (
    channel_id bigint NOT NULL,
    office_id bigint NOT NULL,
    month date NOT NULL CHECK (extract(day FROM month) = 1),
    reported_count integer NOT NULL CHECK (reported_count BETWEEN 0 AND 1000000),
    version bigint NOT NULL DEFAULT 1,
    updated_by_membership_id bigint NOT NULL,
    updated_at timestamptz NOT NULL,
    PRIMARY KEY (channel_id, month),
    FOREIGN KEY (channel_id, office_id) REFERENCES ad_channel (id, office_id) ON DELETE CASCADE,
    FOREIGN KEY (updated_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);
