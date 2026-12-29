SET LOCAL lock_timeout = '3s';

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
