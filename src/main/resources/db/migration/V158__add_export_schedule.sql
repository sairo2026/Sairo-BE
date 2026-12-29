SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

CREATE TABLE public.export_schedule (
    office_id bigint PRIMARY KEY REFERENCES public.office(id),
    enabled boolean NOT NULL,
    frequency varchar(10) NOT NULL CHECK (frequency IN ('MONTHLY', 'QUARTERLY')),
    table_codes jsonb NOT NULL,
    scheduled_by_membership_id bigint NOT NULL,
    next_run_at timestamptz,
    stopped_reason varchar(20)
        CHECK (stopped_reason IN ('OWNER_STOPPED', 'OWNER_CHANGED', 'OFFICE_RESTRICTED', 'OFFICE_CLOSED')),
    version bigint NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CHECK (enabled = (next_run_at IS NOT NULL) AND enabled = (stopped_reason IS NULL)),
    FOREIGN KEY (scheduled_by_membership_id, office_id) REFERENCES public.office_membership (id, office_id)
);

CREATE INDEX ix_export_schedule_due ON public.export_schedule (next_run_at) WHERE enabled;

ALTER TABLE public.export_job ADD COLUMN scheduled_for timestamptz;

CREATE UNIQUE INDEX uq_export_job_schedule
    ON public.export_job (office_id, scheduled_for) WHERE scheduled_for IS NOT NULL;

ALTER TABLE public.export_audit_event
    ALTER COLUMN export_job_id DROP NOT NULL,
    DROP CONSTRAINT export_audit_event_action_check,
    ADD CONSTRAINT export_audit_event_action_check
        CHECK (action IN ('REQUESTED', 'SCHEDULED', 'RETRIED', 'COMPLETED', 'FAILED', 'PERMISSION_REVOKED',
                          'CANCELLED', 'DOWNLOAD_ISSUED', 'FILE_DELETED', 'SCHEDULE_SAVED',
                          'SCHEDULE_STOPPED')),
    ADD CONSTRAINT ck_export_audit_event_job
        CHECK ((export_job_id IS NULL) = (action IN ('SCHEDULE_SAVED', 'SCHEDULE_STOPPED')));

ALTER TABLE public.notification
    DROP CONSTRAINT notification_notification_type_check,
    ADD CONSTRAINT notification_notification_type_check CHECK (
        notification_type IN (
            'OFFICE_REVIEW', 'MEMBERSHIP_APPROVAL_NEEDED', 'INVITATION', 'ASSIGNEE_CHANGED',
            'VISIT_SCHEDULED', 'VISIT_CONFIRMED', 'VISIT_RESCHEDULE_NEEDED', 'VISIT_COMPLETION_PENDING',
            'VISIT_SUPERVISION_CHECK', 'SECURITY_ALERT', 'NOTICE', 'TRIAL_ENDING', 'PLAN_CHANGED', 'PAYMENT',
            'RETURN_SCHEDULED', 'DELETION_SCHEDULED', 'SUPPORT_REPLY', 'TERMS_CHANGED', 'CONTRACT_EXPIRY',
            'OWNER_TRANSFER', 'PRIVACY_REQUEST', 'CONTRACT_SCHEDULE_DUE', 'COBROKERAGE', 'MEMBERSHIP_RESULT',
            'EXPORT_SCHEDULE')) NOT VALID;
ALTER TABLE public.notification VALIDATE CONSTRAINT notification_notification_type_check;
