SET LOCAL lock_timeout = '3s';

CREATE TABLE public.bulk_job (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES public.office(id),
    kind varchar(20) NOT NULL
        CHECK (kind IN ('PROPERTY_ACTIVATE', 'PROPERTY_ASSIGN', 'PROPERTY_CATEGORY', 'CUSTOMER_ASSIGN')),
    status varchar(10) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'CANCELLED', 'FAILED')),
    managing_membership_id bigint,
    category_id bigint,
    only_unassigned boolean NOT NULL DEFAULT false,
    source_batch_id bigint REFERENCES public.import_batch(id) ON DELETE SET NULL,
    created_by_membership_id bigint NOT NULL,
    run_by_membership_id bigint NOT NULL,
    run_by_role varchar(10) NOT NULL,
    run_token integer NOT NULL DEFAULT 0,
    total_count integer NOT NULL CHECK (total_count > 0),
    succeeded_count integer NOT NULL DEFAULT 0,
    unchanged_count integer NOT NULL DEFAULT 0,
    failed_count integer NOT NULL DEFAULT 0,
    conflict_count integer NOT NULL DEFAULT 0,
    announced_token integer NOT NULL DEFAULT 0,
    failure_reason varchar(40),
    created_at timestamptz NOT NULL,
    started_at timestamptz,
    finished_at timestamptz,
    updated_at timestamptz NOT NULL,
    CHECK (succeeded_count >= 0 AND unchanged_count >= 0 AND failed_count >= 0
        AND conflict_count BETWEEN 0 AND failed_count
        AND succeeded_count + unchanged_count + failed_count <= total_count),
    FOREIGN KEY (managing_membership_id, office_id) REFERENCES public.office_membership (id, office_id),
    FOREIGN KEY (created_by_membership_id, office_id) REFERENCES public.office_membership (id, office_id),
    FOREIGN KEY (run_by_membership_id, office_id) REFERENCES public.office_membership (id, office_id)
);

CREATE INDEX ix_bulk_job_office ON public.bulk_job (office_id, id DESC);
CREATE INDEX ix_bulk_job_active ON public.bulk_job (id) WHERE status IN ('PENDING', 'RUNNING');
CREATE INDEX ix_bulk_job_finished ON public.bulk_job (finished_at, id) WHERE finished_at IS NOT NULL;
CREATE INDEX ix_bulk_job_source_batch ON public.bulk_job (source_batch_id) WHERE source_batch_id IS NOT NULL;

CREATE TABLE public.bulk_job_item (
    job_id bigint NOT NULL REFERENCES public.bulk_job(id) ON DELETE CASCADE,
    item_no integer NOT NULL,
    target_id bigint NOT NULL,
    target_version bigint NOT NULL,
    result varchar(10) NOT NULL DEFAULT 'PENDING'
        CHECK (result IN ('PENDING', 'SUCCEEDED', 'UNCHANGED', 'FAILED')),
    reason varchar(60),
    assigned_membership_id bigint,
    run_token integer,
    processed_at timestamptz,
    PRIMARY KEY (job_id, item_no),
    UNIQUE (job_id, target_id)
);

CREATE INDEX ix_bulk_job_item_result ON public.bulk_job_item (job_id, result, item_no);
