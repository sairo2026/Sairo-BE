SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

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
