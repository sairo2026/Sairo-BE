SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '60s';

ALTER TABLE public.contract ADD COLUMN imported boolean;

CREATE INDEX ix_contract_previous ON public.contract (previous_contract_id)
    WHERE previous_contract_id IS NOT NULL;
CREATE INDEX ix_contract_duplicate_of ON public.contract (duplicate_of_contract_id)
    WHERE duplicate_of_contract_id IS NOT NULL;
CREATE INDEX ix_contract_followup_task_contract ON public.contract_followup_task (contract_id);
CREATE INDEX ix_contract_fee_contract ON public.contract_fee (contract_id);

CREATE TABLE public.import_session (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES public.office(id),
    created_by_membership_id bigint NOT NULL,
    name varchar(100),
    status varchar(10) NOT NULL DEFAULT 'IDLE' CHECK (status IN ('IDLE', 'RUNNING')),
    run_mode varchar(10) CHECK (run_mode IN ('EXECUTE', 'RETRY')),
    run_membership_id bigint,
    run_managing_membership_id bigint,
    run_requested_at timestamptz,
    stopped_reason varchar(30),
    stopped_batch_id bigint,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK (status = 'IDLE' OR (run_mode IS NOT NULL AND run_membership_id IS NOT NULL
        AND run_requested_at IS NOT NULL)),
    FOREIGN KEY (created_by_membership_id, office_id) REFERENCES public.office_membership (id, office_id),
    FOREIGN KEY (run_membership_id, office_id) REFERENCES public.office_membership (id, office_id),
    FOREIGN KEY (run_managing_membership_id, office_id) REFERENCES public.office_membership (id, office_id)
);

CREATE INDEX ix_import_session_office ON public.import_session (office_id, id DESC);
CREATE INDEX ix_import_session_running ON public.import_session (office_id, id) WHERE status = 'RUNNING';

ALTER TABLE public.import_batch
    ADD COLUMN session_id bigint REFERENCES public.import_session(id);

CREATE INDEX ix_import_batch_session ON public.import_batch (session_id, id) WHERE session_id IS NOT NULL;
