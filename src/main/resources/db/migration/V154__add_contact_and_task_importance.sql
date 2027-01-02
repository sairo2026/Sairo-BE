SET LOCAL lock_timeout = '3s';

DO $$
DECLARE
    relations text[] := ARRAY['task', 'customer_consultation', 'customer_consultation_revision'];
    lead_no integer := 1;
    try_no integer;
    deadline timestamptz := clock_timestamp() + interval '20 seconds';
BEGIN
    LOOP
        BEGIN
            try_no := lead_no;
            EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE', relations[lead_no]);
            FOR i IN 1..array_length(relations, 1) LOOP
                CONTINUE WHEN i = lead_no;
                try_no := i;
                EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE NOWAIT', relations[i]);
            END LOOP;
            EXIT;
        EXCEPTION WHEN lock_not_available THEN
            IF clock_timestamp() > deadline THEN
                RAISE;
            END IF;
            lead_no := try_no;
            PERFORM pg_sleep(0.1);
        END;
    END LOOP;
END;
$$;

ALTER TABLE task
    ADD COLUMN task_kind varchar(20),
    ADD COLUMN importance smallint NOT NULL DEFAULT 2,
    ADD CONSTRAINT task_task_kind_check CHECK (task_kind IN ('RECONTACT', 'SITE_VISIT')) NOT VALID,
    ADD CONSTRAINT task_importance_check CHECK (importance BETWEEN 1 AND 3) NOT VALID;

ALTER TABLE customer_consultation
    ADD COLUMN contact_method varchar(20),
    ADD CONSTRAINT customer_consultation_contact_method_check
        CHECK (contact_method IN ('PHONE', 'SMS', 'MESSENGER', 'IN_PERSON')) NOT VALID;

ALTER TABLE customer_consultation_revision
    ADD COLUMN previous_contact_method varchar(20),
    ADD CONSTRAINT customer_consultation_revision_previous_contact_method_check
        CHECK (previous_contact_method IN ('PHONE', 'SMS', 'MESSENGER', 'IN_PERSON')) NOT VALID;

CREATE FUNCTION public.sairo_consultation_revision_contact_method() RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NEW.previous_contact_method IS NULL THEN
        SELECT c.contact_method INTO NEW.previous_contact_method
        FROM public.customer_consultation c WHERE c.id = NEW.consultation_id;
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_consultation_revision_contact_method() FROM PUBLIC;

CREATE TRIGGER customer_consultation_revision_contact_method
    BEFORE INSERT ON public.customer_consultation_revision
    FOR EACH ROW EXECUTE FUNCTION public.sairo_consultation_revision_contact_method();

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        IF to_regclass('public.ix_task_office_marked_todo') IS NULL THEN
            CREATE INDEX ix_task_office_marked_todo ON task (office_id, importance, due_date, due_time, id)
                WHERE status = 'TODO' AND importance <> 2;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_office_marked_todo'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_office_marked_todo index is not valid';
        END IF;
        IF to_regclass('public.ix_task_office_recontact_todo') IS NULL THEN
            CREATE INDEX ix_task_office_recontact_todo ON task (office_id, due_date, due_time NULLS FIRST, id)
                WHERE task_kind = 'RECONTACT' AND status = 'TODO';
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_office_recontact_todo'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_office_recontact_todo index is not valid';
        END IF;
        IF to_regclass('public.ix_task_assignee_marked_todo') IS NULL THEN
            CREATE INDEX ix_task_assignee_marked_todo ON task (assignee_membership_id, due_date, due_time NULLS FIRST, id)
                WHERE status = 'TODO' AND (importance = 1 OR task_kind = 'RECONTACT');
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_assignee_marked_todo'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_assignee_marked_todo index is not valid';
        END IF;
        IF to_regclass('public.ix_task_office_high_todo') IS NULL THEN
            CREATE INDEX ix_task_office_high_todo ON task (office_id, due_date, due_time NULLS FIRST, id)
                WHERE status = 'TODO' AND importance = 1;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_office_high_todo'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_office_high_todo index is not valid';
        END IF;
        IF to_regclass('public.ix_task_assignee_todo') IS NULL THEN
            CREATE INDEX ix_task_assignee_todo ON task (assignee_membership_id, importance, due_date, due_time, id)
                WHERE status = 'TODO';
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_assignee_todo'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_assignee_todo index is not valid';
        END IF;
        IF to_regclass('public.ix_task_customer_recontact_todo') IS NULL THEN
            CREATE INDEX ix_task_customer_recontact_todo ON task (related_customer_id, due_date)
                WHERE task_kind = 'RECONTACT' AND status = 'TODO';
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_customer_recontact_todo'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_customer_recontact_todo index is not valid';
        END IF;
        IF to_regclass('public.ix_work_share_office_task') IS NULL THEN
            CREATE INDEX ix_work_share_office_task ON work_share (office_id, target_id)
                WHERE target_type = 'TASK';
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_work_share_office_task'::regclass
              AND indrelid = 'public.work_share'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_work_share_office_task index is not valid';
        END IF;
    END IF;
END;
$$;
