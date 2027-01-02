SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
DECLARE
    relations text[] := ARRAY['work_assignment_event', 'task', 'office_membership', 'office'];
    modes text[] := ARRAY['ACCESS EXCLUSIVE', 'SHARE ROW EXCLUSIVE', 'SHARE ROW EXCLUSIVE', 'SHARE ROW EXCLUSIVE'];
    lead_no integer := 1;
    try_no integer;
    deadline timestamptz := clock_timestamp() + interval '20 seconds';
BEGIN
    LOOP
        BEGIN
            try_no := lead_no;
            EXECUTE format('LOCK TABLE public.%I IN %s MODE', relations[lead_no], modes[lead_no]);
            FOR i IN 1..array_length(relations, 1) LOOP
                CONTINUE WHEN i = lead_no;
                try_no := i;
                EXECUTE format('LOCK TABLE public.%I IN %s MODE NOWAIT', relations[i], modes[i]);
            END LOOP;
            EXIT;
        EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
            IF clock_timestamp() > deadline THEN
                RAISE;
            END IF;
            lead_no := try_no;
            PERFORM pg_sleep(0.1);
        END;
    END LOOP;
END;
$$;

ALTER TABLE work_assignment_event
    DROP CONSTRAINT work_assignment_event_target_type_check,
    ADD CONSTRAINT work_assignment_event_target_type_check
        CHECK (target_type IN ('CUSTOMER', 'PROPERTY', 'TASK', 'CONTRACT', 'VISIT')) NOT VALID;

CREATE TABLE work_delegation (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id) ON DELETE CASCADE,
    from_membership_id bigint NOT NULL,
    from_role varchar(10) NOT NULL CHECK (from_role IN ('OWNER', 'AGENT', 'DEPUTY')),
    to_membership_id bigint NOT NULL,
    return_on date NOT NULL,
    status varchar(10) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RETURNED', 'CANCELLED')),
    total_count integer NOT NULL DEFAULT 0 CHECK (total_count >= 0),
    remaining_count integer NOT NULL DEFAULT 0 CHECK (remaining_count BETWEEN 0 AND total_count),
    returned_count integer NOT NULL DEFAULT 0 CHECK (returned_count >= 0),
    next_return_at timestamptz,
    return_attempts smallint NOT NULL DEFAULT 0 CHECK (return_attempts >= 0),
    stop_reason varchar(20) CHECK (stop_reason IN ('MEMBER_UNAVAILABLE', 'VISITS_LEFT', 'FAILED')),
    created_by_membership_id bigint NOT NULL,
    created_at timestamptz NOT NULL,
    closed_at timestamptz,
    CHECK (from_membership_id <> to_membership_id),
    CHECK ((status = 'ACTIVE') = (closed_at IS NULL)),
    CHECK (next_return_at IS NULL OR (status = 'ACTIVE' AND stop_reason IS NULL)),
    FOREIGN KEY (from_membership_id, office_id) REFERENCES office_membership (id, office_id) ON DELETE CASCADE,
    FOREIGN KEY (to_membership_id, office_id) REFERENCES office_membership (id, office_id) ON DELETE CASCADE,
    FOREIGN KEY (created_by_membership_id, office_id) REFERENCES office_membership (id, office_id) ON DELETE CASCADE
);

CREATE INDEX ix_work_delegation_office_status ON work_delegation (office_id, status, id DESC);

CREATE INDEX ix_work_delegation_due ON work_delegation (next_return_at, id)
    WHERE next_return_at IS NOT NULL;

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
    last_event_id bigint NOT NULL CHECK (last_event_id >= 0),
    CHECK ((claimed_by_membership_id IS NULL) = (claimed_at IS NULL)),
    FOREIGN KEY (opened_by_membership_id, office_id) REFERENCES office_membership (id, office_id) ON DELETE CASCADE,
    FOREIGN KEY (claimed_by_membership_id, office_id) REFERENCES office_membership (id, office_id) ON DELETE CASCADE
);

CREATE INDEX ix_open_task_office_waiting ON open_task (office_id, task_id DESC)
    WHERE claimed_by_membership_id IS NULL;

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
