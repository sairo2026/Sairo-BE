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

CREATE TABLE public.import_upload (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES public.office(id),
    membership_id bigint NOT NULL,
    session_id bigint NOT NULL REFERENCES public.import_session(id),
    target_type varchar(10) NOT NULL CHECK (target_type IN ('CUSTOMER', 'PROPERTY', 'CONTRACT')),
    file_name varchar(255) NOT NULL,
    file_size bigint NOT NULL CHECK (file_size > 0),
    file_sha256 varchar(64) NOT NULL,
    part_bytes integer NOT NULL CHECK (part_bytes > 0),
    part_count integer NOT NULL CHECK (part_count > 0),
    status varchar(10) NOT NULL DEFAULT 'UPLOADING'
        CHECK (status IN ('UPLOADING', 'SPLITTING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    failure_code varchar(30),
    total_rows integer,
    total_files integer,
    created_files integer NOT NULL DEFAULT 0 CHECK (created_files >= 0),
    created_rows integer NOT NULL DEFAULT 0 CHECK (created_rows >= 0),
    run_token integer NOT NULL DEFAULT 0,
    run_attempts integer NOT NULL DEFAULT 0,
    heartbeat_at timestamptz,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK (created_files <= total_files),
    FOREIGN KEY (membership_id, office_id) REFERENCES public.office_membership (id, office_id)
);

CREATE INDEX ix_import_upload_office ON public.import_upload (office_id, id DESC);
CREATE INDEX ix_import_upload_session ON public.import_upload (session_id, id DESC);
CREATE INDEX ix_import_upload_active ON public.import_upload (id) WHERE status IN ('UPLOADING', 'SPLITTING');

CREATE TABLE public.import_upload_part (
    upload_id bigint NOT NULL REFERENCES public.import_upload(id) ON DELETE CASCADE,
    part_no integer NOT NULL CHECK (part_no >= 0),
    object_key varchar(500) NOT NULL,
    part_sha256 varchar(64) NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (upload_id, part_no)
);
