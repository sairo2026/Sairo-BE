SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

DO $$
DECLARE
    relations text[] := ARRAY['task', 'contract_status_history', 'office', 'office_membership'];
    modes text[] := ARRAY['ACCESS EXCLUSIVE', 'ACCESS EXCLUSIVE', 'SHARE ROW EXCLUSIVE', 'SHARE ROW EXCLUSIVE'];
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

ALTER TABLE public.task
    ADD COLUMN auto_completed_at TIMESTAMPTZ,
    DROP CONSTRAINT task_source_type_check,
    ADD CONSTRAINT task_source_type_check CHECK (
        source_type IN ('MANUAL', 'VISIT', 'CONTRACT_BALANCE', 'CONTRACT_MATURITY',
                        'CONTRACT_INTERIM', 'CONTRACT_MOVE_IN')) NOT VALID;

CREATE TABLE public.contract_notice_timing (
    office_id                BIGINT      NOT NULL REFERENCES public.office (id) ON DELETE CASCADE,
    notice_kind              VARCHAR(20) NOT NULL
        CHECK (notice_kind IN ('LEASE_EXPIRY', 'INTERIM', 'BALANCE', 'MOVE_IN')),
    lead_days                SMALLINT[],
    changed_at               TIMESTAMPTZ NOT NULL,
    changed_by_membership_id BIGINT      NOT NULL,
    PRIMARY KEY (office_id, notice_kind),
    FOREIGN KEY (changed_by_membership_id, office_id)
        REFERENCES public.office_membership (id, office_id),
    CHECK (notice_kind <> 'LEASE_EXPIRY' OR lead_days IS NULL),
    CHECK (lead_days IS NULL
           OR (cardinality(lead_days) <= 6
               AND array_position(lead_days, NULL) IS NULL
               AND 1 <= ALL (lead_days)
               AND 90 >= ALL (lead_days)))
);

ALTER TABLE public.contract_status_history
    ADD COLUMN change_origin VARCHAR(10);

ALTER TABLE public.contract_status_history
    ADD CONSTRAINT ck_contract_status_history_change_origin
        CHECK (change_origin IN ('AUTO')) NOT VALID;

DO $$
DECLARE
    deferred boolean := current_setting('sairo.defer_customer_phone_pair_backfill', true)
                        IS NOT DISTINCT FROM 'on';
    target record;
BEGIN
    FOR target IN
        SELECT * FROM (VALUES
            ('ix_contract_payment_transaction_schedule',
             'ON public.contract_payment_transaction USING btree (schedule_id)'),
            ('ix_task_source',
             'ON public.task USING btree (source_id, source_type) WHERE (source_id IS NOT NULL)')
        ) AS wanted (name, definition)
    LOOP
        IF to_regclass('public.' || target.name) IS NULL THEN
            IF NOT deferred THEN
                EXECUTE format('CREATE INDEX %I %s', target.name, target.definition);
            END IF;
        ELSIF NOT EXISTS (
            SELECT FROM pg_catalog.pg_index i
            WHERE i.indexrelid = to_regclass('public.' || target.name)
              AND pg_get_indexdef(i.indexrelid)
                  = format('CREATE INDEX %I %s', target.name, target.definition)
              AND i.indislive AND (deferred OR (i.indisvalid AND i.indisready))
        ) THEN
            RAISE EXCEPTION 'V150 % is invalid or has an unexpected definition', target.name;
        END IF;
    END LOOP;
END $$;
