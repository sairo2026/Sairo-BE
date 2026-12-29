SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM pg_catalog.pg_index i
        JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
        WHERE i.indrelid = 'public.contract'::regclass
          AND c.relname IN ('ix_contract_office_signed_date',
                            'ix_contract_office_balance_due_date',
                            'ix_contract_office_manager_created')
          AND NOT i.indisvalid
    ) THEN
        RAISE EXCEPTION 'contract list index is invalid; drop it and build it again';
    END IF;
END;
$$;

CREATE INDEX IF NOT EXISTS ix_contract_office_signed_date
    ON public.contract (office_id, signed_date, id);
CREATE INDEX IF NOT EXISTS ix_contract_office_balance_due_date
    ON public.contract (office_id, balance_due_date, id);
CREATE INDEX IF NOT EXISTS ix_contract_office_manager_created
    ON public.contract (office_id, managing_membership_id, created_at DESC, id DESC);

CREATE TABLE public.contract_checklist_setting (
    office_id                BIGINT      NOT NULL REFERENCES public.office (id) ON DELETE CASCADE,
    item_kind                VARCHAR(20) NOT NULL
        CHECK (item_kind IN ('MOVE_OUT', 'UTILITY_SETTLEMENT', 'REPORT_FILING')),
    active                   BOOLEAN     NOT NULL,
    changed_at               TIMESTAMPTZ NOT NULL,
    changed_by_membership_id BIGINT      NOT NULL,
    PRIMARY KEY (office_id, item_kind),
    FOREIGN KEY (changed_by_membership_id, office_id)
        REFERENCES public.office_membership (id, office_id)
);

CREATE TABLE public.contract_checklist_record (
    contract_id               BIGINT      NOT NULL,
    item_kind                 VARCHAR(20) NOT NULL
        CHECK (item_kind IN ('MOVE_OUT', 'UTILITY_SETTLEMENT', 'REPORT_FILING')),
    version                   BIGINT      NOT NULL CHECK (version > 1),
    office_id                 BIGINT      NOT NULL,
    status                    VARCHAR(20) NOT NULL
        CHECK (status IN ('OPEN', 'DONE', 'NOT_APPLICABLE')),
    recorded_at               TIMESTAMPTZ NOT NULL,
    recorded_by_membership_id BIGINT      NOT NULL,
    PRIMARY KEY (contract_id, item_kind, version),
    FOREIGN KEY (contract_id, office_id)
        REFERENCES public.contract (id, office_id) ON DELETE CASCADE,
    FOREIGN KEY (recorded_by_membership_id, office_id)
        REFERENCES public.office_membership (id, office_id)
);
