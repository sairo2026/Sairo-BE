SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

DO $$
DECLARE
    relations text[] := ARRAY['bulk_job', 'bulk_job_item', 'import_batch', 'import_session', 'office_membership', 'office'];
    modes text[] := ARRAY['ACCESS EXCLUSIVE', 'ACCESS EXCLUSIVE', 'SHARE ROW EXCLUSIVE', 'SHARE ROW EXCLUSIVE',
        'SHARE ROW EXCLUSIVE', 'SHARE ROW EXCLUSIVE'];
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

CREATE TABLE public.property_activation (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES public.office (id),
    kind varchar(10) NOT NULL CHECK (kind IN ('ACTIVATE', 'UNDO')),
    status varchar(10) NOT NULL
        CHECK (status IN ('WAITING', 'RUNNING', 'COMPLETED', 'STOPPED', 'CANCELLED')),
    scope varchar(20) NOT NULL CHECK (scope IN ('IMPORT_SESSION', 'IMPORT_BATCH', 'FILTER', 'ITEMS')),
    session_id bigint REFERENCES public.import_session (id) ON DELETE SET NULL,
    batch_id bigint REFERENCES public.import_batch (id) ON DELETE SET NULL,
    filter jsonb,
    source_activation_id bigint REFERENCES public.property_activation (id) ON DELETE SET NULL,
    managing_membership_id bigint,
    unresolved_manager_id bigint,
    after_import boolean NOT NULL DEFAULT false,
    files_listed boolean NOT NULL DEFAULT false,
    created_by_membership_id bigint NOT NULL,
    total_count integer CHECK (total_count >= 0),
    after_target_id bigint NOT NULL DEFAULT 0,
    succeeded_count integer NOT NULL DEFAULT 0,
    unchanged_count integer NOT NULL DEFAULT 0,
    failed_count integer NOT NULL DEFAULT 0,
    reason_counts jsonb NOT NULL DEFAULT '{}'::jsonb,
    stop_reason varchar(40),
    waiting_since timestamptz,
    created_at timestamptz NOT NULL,
    started_at timestamptz,
    finished_at timestamptz,
    updated_at timestamptz NOT NULL,
    CHECK ((status IN ('WAITING', 'RUNNING')) = (finished_at IS NULL)),
    FOREIGN KEY (managing_membership_id, office_id) REFERENCES public.office_membership (id, office_id),
    FOREIGN KEY (unresolved_manager_id, office_id) REFERENCES public.office_membership (id, office_id),
    FOREIGN KEY (created_by_membership_id, office_id) REFERENCES public.office_membership (id, office_id)
);

CREATE INDEX ix_property_activation_office ON public.property_activation (office_id, id DESC);
CREATE INDEX ix_property_activation_active ON public.property_activation (updated_at, id)
    WHERE finished_at IS NULL;
CREATE INDEX ix_property_activation_finished ON public.property_activation (finished_at, id)
    WHERE finished_at IS NOT NULL;
CREATE UNIQUE INDEX uq_property_activation_session ON public.property_activation (session_id)
    WHERE finished_at IS NULL AND kind = 'ACTIVATE' AND session_id IS NOT NULL;
CREATE UNIQUE INDEX uq_property_activation_batch ON public.property_activation (batch_id)
    WHERE finished_at IS NULL AND kind = 'ACTIVATE' AND batch_id IS NOT NULL;
CREATE UNIQUE INDEX uq_property_activation_source ON public.property_activation (source_activation_id)
    WHERE finished_at IS NULL AND source_activation_id IS NOT NULL;

CREATE TABLE public.property_activation_file (
    activation_id bigint NOT NULL REFERENCES public.property_activation (id) ON DELETE CASCADE,
    batch_id bigint NOT NULL REFERENCES public.import_batch (id) ON DELETE CASCADE,
    status varchar(10) NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'SKIPPED')),
    total_count integer NOT NULL DEFAULT 0 CHECK (total_count >= 0),
    after_target_id bigint NOT NULL DEFAULT 0,
    succeeded_count integer NOT NULL DEFAULT 0,
    unchanged_count integer NOT NULL DEFAULT 0,
    failed_count integer NOT NULL DEFAULT 0,
    reason_counts jsonb NOT NULL DEFAULT '{}'::jsonb,
    PRIMARY KEY (activation_id, batch_id)
);

CREATE INDEX ix_property_activation_file_batch ON public.property_activation_file (batch_id);

ALTER TABLE public.bulk_job
    ADD COLUMN activation_id bigint REFERENCES public.property_activation (id),
    ADD COLUMN reason_counts jsonb;

CREATE INDEX ix_bulk_job_activation ON public.bulk_job (activation_id, id) WHERE activation_id IS NOT NULL;

ALTER TABLE public.bulk_job_item
    ADD COLUMN address text,
    ADD COLUMN duplicate_override_reason text,
    ADD COLUMN import_link_id bigint,
    ADD COLUMN undo_result varchar(10),
    ADD COLUMN undo_reason varchar(60);

COMMENT ON TABLE public.property_activation IS
    '매물 초안을 활성화하거나 되돌리는 작업 하나. 실제 처리는 activation_id로 이어진 bulk_job이 나눠 한다.';
COMMENT ON COLUMN public.property_activation.unresolved_manager_id IS
    '가져온 자료의 담당자를 찾지 못한 매물에만 채울 담당자. 없으면 그 매물은 초안으로 남긴다.';
COMMENT ON COLUMN public.bulk_job_item.address IS '비어 있는 주소에 채울 값. 처리하면 지운다.';
