SET LOCAL lock_timeout = '3s';

CREATE TABLE office_customer_intake_default (
    office_id bigint PRIMARY KEY REFERENCES office(id) ON DELETE CASCADE,
    data_source varchar(100) NOT NULL,
    processing_basis varchar(30) NOT NULL CHECK (processing_basis IN ('CONSENT', 'CONTRACT_PERFORMANCE', 'LEGAL_OBLIGATION', 'LEGITIMATE_INTEREST', 'OTHER_LAW')),
    data_purpose varchar(200) NOT NULL,
    retention_months integer NOT NULL CHECK (retention_months BETWEEN 1 AND 120),
    updated_by_membership_id bigint NOT NULL,
    updated_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1,
    FOREIGN KEY (updated_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE TABLE quick_record (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id) ON DELETE CASCADE,
    customer_id bigint UNIQUE REFERENCES customer(id) ON DELETE CASCADE,
    property_id bigint UNIQUE REFERENCES property(id) ON DELETE CASCADE,
    created_by_membership_id bigint NOT NULL,
    created_at timestamptz NOT NULL,
    completed_by_membership_id bigint,
    completed_at timestamptz,
    CHECK (num_nonnulls(customer_id, property_id) = 1),
    CHECK ((completed_at IS NULL) = (completed_by_membership_id IS NULL)),
    FOREIGN KEY (created_by_membership_id, office_id) REFERENCES office_membership (id, office_id),
    FOREIGN KEY (completed_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE INDEX ix_quick_record_open ON quick_record (office_id, id DESC) INCLUDE (created_at)
    WHERE completed_at IS NULL;

INSERT INTO property_category (office_id, code, name, is_system, active)
VALUES (NULL, 'UNCLASSIFIED', '미분류', true, false)
ON CONFLICT (code) WHERE office_id IS NULL DO NOTHING;

CREATE TABLE customer_inquiry (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id) ON DELETE CASCADE,
    customer_id bigint NOT NULL REFERENCES customer(id),
    role varchar(10) NOT NULL CHECK (role IN ('DEMAND', 'OWNER', 'OCCUPANT')),
    title varchar(100),
    demand_condition_id bigint REFERENCES customer_demand_condition(id) ON DELETE SET NULL,
    property_id bigint REFERENCES property(id),
    status varchar(12) NOT NULL CHECK (status IN ('INQUIRY', 'CONTACTED', 'RECOMMENDED', 'VISITED', 'CONTRACTED', 'ON_HOLD', 'FAILED')),
    status_note varchar(200),
    visit_method varchar(20)
        CHECK (visit_method IN ('CONTACT_FIRST', 'OCCUPANT_PRESENT', 'STAFF_ACCOMPANIED', 'ANYTIME')),
    status_changed_at timestamptz NOT NULL,
    created_by_membership_id bigint NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1,
    CHECK (role = 'DEMAND' OR demand_condition_id IS NULL),
    FOREIGN KEY (created_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE INDEX ix_customer_inquiry_customer ON customer_inquiry (customer_id, updated_at DESC, id DESC);
CREATE INDEX ix_customer_inquiry_condition ON customer_inquiry (demand_condition_id)
    WHERE demand_condition_id IS NOT NULL;
CREATE INDEX ix_customer_inquiry_property ON customer_inquiry (property_id)
    WHERE property_id IS NOT NULL;

CREATE TABLE customer_inquiry_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    inquiry_id bigint NOT NULL REFERENCES customer_inquiry(id) ON DELETE CASCADE,
    from_status varchar(12) NOT NULL,
    to_status varchar(12) NOT NULL,
    actor_membership_id bigint NOT NULL REFERENCES office_membership(id),
    created_at timestamptz NOT NULL
);

CREATE INDEX ix_customer_inquiry_event_inquiry ON customer_inquiry_event (inquiry_id, id DESC);

CREATE TABLE customer_contact_hours (
    customer_id bigint PRIMARY KEY REFERENCES customer(id) ON DELETE CASCADE,
    office_id bigint NOT NULL REFERENCES office(id) ON DELETE CASCADE,
    windows jsonb NOT NULL CHECK (jsonb_typeof(windows) = 'array'),
    note varchar(100),
    updated_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1
);
