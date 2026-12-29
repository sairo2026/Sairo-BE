SET LOCAL lock_timeout = '3s';

LOCK TABLE customer, property, contract, visit_coordination, task IN SHARE ROW EXCLUSIVE MODE;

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

CREATE FUNCTION public.sairo_deleted_record_cleanup() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM old_rows) THEN
        RETURN NULL;
    END IF;
    DELETE FROM public.work_share s
    USING old_rows o
    WHERE s.target_type = TG_ARGV[0] AND s.target_id = o.id AND s.office_id = o.office_id;
    IF TG_ARGV[0] <> 'TASK' THEN
        DELETE FROM public.recent_record r
        USING old_rows o, public.office_membership m
        WHERE m.office_id = o.office_id AND r.membership_id = m.id
          AND r.target_type = TG_ARGV[0] AND r.target_id = o.id;
    END IF;
    WITH gone AS (
        DELETE FROM public.work_delegation_item i
        USING old_rows o, public.work_delegation d
        WHERE d.office_id = o.office_id AND i.delegation_id = d.id
          AND i.target_type = TG_ARGV[0] AND i.target_id = o.id
        RETURNING i.delegation_id, i.closed_at
    ), totals AS (
        SELECT g.delegation_id, count(*)::int AS removed,
               (count(*) FILTER (WHERE g.closed_at IS NULL))::int AS waiting
        FROM gone g GROUP BY g.delegation_id
    )
    UPDATE public.work_delegation d
    SET total_count = d.total_count - t.removed,
        remaining_count = d.remaining_count - t.waiting,
        status = CASE WHEN d.remaining_count = t.waiting THEN 'RETURNED' ELSE d.status END,
        closed_at = CASE WHEN d.remaining_count = t.waiting THEN coalesce(d.closed_at, now()) END
    FROM totals t
    WHERE d.id = t.delegation_id;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_deleted_record_cleanup() FROM PUBLIC;

CREATE TRIGGER customer_deleted_record_cleanup
    AFTER DELETE ON public.customer
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_deleted_record_cleanup('CUSTOMER');

CREATE TRIGGER property_deleted_record_cleanup
    AFTER DELETE ON public.property
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_deleted_record_cleanup('PROPERTY');

CREATE TRIGGER contract_deleted_record_cleanup
    AFTER DELETE ON public.contract
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_deleted_record_cleanup('CONTRACT');

CREATE TRIGGER visit_coordination_deleted_record_cleanup
    AFTER DELETE ON public.visit_coordination
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_deleted_record_cleanup('VISIT');

CREATE TRIGGER task_deleted_record_cleanup
    AFTER DELETE ON public.task
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_deleted_record_cleanup('TASK');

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
