SET LOCAL lock_timeout = '3s';

LOCK TABLE customer, property, contract, visit_coordination IN SHARE ROW EXCLUSIVE MODE;
LOCK TABLE task IN ACCESS EXCLUSIVE MODE;

ALTER TABLE task
    ADD COLUMN importance smallint NOT NULL DEFAULT 2,
    ADD CONSTRAINT task_importance_check CHECK (importance BETWEEN 1 AND 3) NOT VALID;

ALTER TABLE task DROP CONSTRAINT task_task_kind_check;
ALTER TABLE task
    ADD CONSTRAINT task_task_kind_check CHECK (task_kind IN ('RECONTACT', 'SITE_VISIT')) NOT VALID;

CREATE TABLE record_change_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id) ON DELETE CASCADE,
    target_type varchar(10) NOT NULL CHECK (target_type IN ('CUSTOMER', 'PROPERTY')),
    target_id bigint NOT NULL,
    actor_membership_id bigint NOT NULL,
    changed_fields text[] NOT NULL CHECK (cardinality(changed_fields) > 0),
    changed_at timestamptz NOT NULL,
    FOREIGN KEY (actor_membership_id, office_id) REFERENCES office_membership (id, office_id)
);

CREATE INDEX ix_record_change_event_target
    ON record_change_event (office_id, target_type, target_id, id DESC);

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
    IF TG_ARGV[0] IN ('CUSTOMER', 'PROPERTY') THEN
        DELETE FROM public.record_change_event e
        USING old_rows o
        WHERE e.office_id = o.office_id AND e.target_type = TG_ARGV[0] AND e.target_id = o.id;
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
        ALTER TABLE task VALIDATE CONSTRAINT task_importance_check;
        ALTER TABLE task VALIDATE CONSTRAINT task_task_kind_check;
        IF to_regclass('public.ix_task_office_importance_todo') IS NULL THEN
            CREATE INDEX ix_task_office_importance_todo ON task (office_id, importance, due_date, due_time, id)
                WHERE status = 'TODO';
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_office_importance_todo'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_office_importance_todo index is not valid';
        END IF;
        IF to_regclass('public.ix_task_office_recontact_todo') IS NULL THEN
            CREATE INDEX ix_task_office_recontact_todo ON task (office_id, due_date, due_time, id)
                WHERE task_kind = 'RECONTACT' AND status = 'TODO';
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_office_recontact_todo'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_office_recontact_todo index is not valid';
        END IF;
    END IF;
END;
$$;
