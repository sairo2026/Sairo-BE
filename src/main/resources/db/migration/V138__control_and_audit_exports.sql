SET LOCAL lock_timeout = '3s';

ALTER TABLE public.export_job
    ADD COLUMN period_from date,
    ADD COLUMN period_to date,
    ADD COLUMN retry_of_id bigint REFERENCES public.export_job(id) ON DELETE SET NULL,
    ADD COLUMN recheck_permission boolean,
    ADD COLUMN run_token integer NOT NULL DEFAULT 0,
    ADD COLUMN worked_at timestamptz,
    ADD COLUMN completed_at timestamptz,
    DROP CONSTRAINT export_job_status_check,
    ADD CONSTRAINT export_job_status_check
        CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    ADD CONSTRAINT ck_export_job_period CHECK (period_from <= period_to);

CREATE UNIQUE INDEX uq_export_job_retry ON public.export_job (retry_of_id) WHERE retry_of_id IS NOT NULL;

CREATE TABLE public.export_audit_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES public.office(id),
    export_job_id bigint NOT NULL REFERENCES public.export_job(id) ON DELETE CASCADE,
    actor_membership_id bigint,
    action varchar(20) NOT NULL
        CHECK (action IN ('REQUESTED', 'COMPLETED', 'FAILED', 'PERMISSION_REVOKED', 'CANCELLED',
                          'DOWNLOAD_ISSUED', 'FILE_DELETED')),
    occurred_at timestamptz NOT NULL,
    FOREIGN KEY (actor_membership_id, office_id) REFERENCES public.office_membership (id, office_id)
);

CREATE INDEX ix_export_audit_event_job ON public.export_audit_event (export_job_id, id);
CREATE INDEX ix_export_audit_event_office ON public.export_audit_event (office_id);
