SET LOCAL lock_timeout = '3s';

ALTER TABLE work_assignment_event
    DROP CONSTRAINT work_assignment_event_target_type_check,
    ADD CONSTRAINT work_assignment_event_target_type_check
        CHECK (target_type IN ('CUSTOMER', 'PROPERTY', 'TASK', 'CONTRACT', 'VISIT')) NOT VALID;

CREATE TABLE work_delegation (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id) ON DELETE CASCADE,
    from_membership_id bigint NOT NULL,
    to_membership_id bigint NOT NULL,
    return_on date NOT NULL,
    status varchar(10) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RETURNED')),
    total_count integer NOT NULL DEFAULT 0 CHECK (total_count >= 0),
    remaining_count integer NOT NULL DEFAULT 0 CHECK (remaining_count BETWEEN 0 AND total_count),
    created_by_membership_id bigint NOT NULL,
    created_at timestamptz NOT NULL,
    closed_at timestamptz,
    CHECK (from_membership_id <> to_membership_id),
    FOREIGN KEY (from_membership_id, office_id) REFERENCES office_membership (id, office_id),
    FOREIGN KEY (to_membership_id, office_id) REFERENCES office_membership (id, office_id),
    FOREIGN KEY (created_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE INDEX ix_work_delegation_office_status ON work_delegation (office_id, status, id DESC);

CREATE TABLE work_delegation_item (
    delegation_id bigint NOT NULL REFERENCES work_delegation(id) ON DELETE CASCADE,
    target_type varchar(10) NOT NULL CHECK (target_type IN ('CUSTOMER', 'PROPERTY', 'TASK', 'CONTRACT', 'VISIT')),
    target_id bigint NOT NULL,
    event_id bigint NOT NULL,
    closed_at timestamptz,
    PRIMARY KEY (delegation_id, target_type, target_id)
);

CREATE INDEX ix_work_delegation_item_open ON work_delegation_item (delegation_id, target_type, target_id)
    WHERE closed_at IS NULL;

CREATE TABLE open_task (
    task_id bigint PRIMARY KEY REFERENCES task(id) ON DELETE CASCADE,
    office_id bigint NOT NULL REFERENCES office(id) ON DELETE CASCADE,
    opened_by_membership_id bigint NOT NULL,
    opened_at timestamptz NOT NULL,
    claimed_by_membership_id bigint,
    claimed_at timestamptz,
    CHECK ((claimed_by_membership_id IS NULL) = (claimed_at IS NULL)),
    FOREIGN KEY (opened_by_membership_id, office_id) REFERENCES office_membership (id, office_id),
    FOREIGN KEY (claimed_by_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE INDEX ix_open_task_office_waiting ON open_task (office_id, task_id DESC)
    WHERE claimed_by_membership_id IS NULL;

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

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        IF to_regclass('public.ix_contract_office_manager_open') IS NULL THEN
            CREATE INDEX ix_contract_office_manager_open ON contract (office_id, managing_membership_id, id DESC)
                WHERE contract_status IN ('DRAFT', 'SIGNED');
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_contract_office_manager_open'::regclass
              AND indrelid = 'public.contract'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_contract_office_manager_open index is not valid';
        END IF;
        IF to_regclass('public.ix_property_office_manager_updated') IS NULL THEN
            CREATE INDEX ix_property_office_manager_updated ON property (office_id, managing_membership_id, updated_at DESC, id DESC)
                WHERE deleted_at IS NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_property_office_manager_updated'::regclass
              AND indrelid = 'public.property'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_property_office_manager_updated index is not valid';
        END IF;
        ALTER TABLE work_assignment_event
            VALIDATE CONSTRAINT work_assignment_event_target_type_check;
    END IF;
END;
$$;
