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

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        ALTER TABLE task VALIDATE CONSTRAINT task_importance_check;
        ALTER TABLE task VALIDATE CONSTRAINT task_task_kind_check;
        ALTER TABLE customer_consultation
            VALIDATE CONSTRAINT customer_consultation_contact_method_check;
        ALTER TABLE customer_consultation_revision
            VALIDATE CONSTRAINT customer_consultation_revision_previous_contact_method_check;
        IF to_regclass('public.ix_task_office_importance_todo') IS NULL THEN
            CREATE INDEX ix_task_office_importance_todo ON task (office_id, importance, due_date, due_time NULLS FIRST, id)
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
    END IF;
END;
$$;
