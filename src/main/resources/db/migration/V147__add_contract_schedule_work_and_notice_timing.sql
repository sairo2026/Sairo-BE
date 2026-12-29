SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE public.task
    DROP CONSTRAINT task_source_type_check,
    ADD CONSTRAINT task_source_type_check CHECK (
        source_type IN ('MANUAL', 'VISIT', 'CONTRACT_BALANCE', 'CONTRACT_MATURITY',
                        'CONTRACT_INTERIM', 'CONTRACT_MOVE_IN')) NOT VALID;

ALTER TABLE public.notification
    DROP CONSTRAINT notification_notification_type_check,
    ADD CONSTRAINT notification_notification_type_check CHECK (
        notification_type IN ('OFFICE_REVIEW', 'MEMBERSHIP_APPROVAL_NEEDED', 'INVITATION',
            'ASSIGNEE_CHANGED', 'VISIT_SCHEDULED', 'VISIT_CONFIRMED', 'VISIT_RESCHEDULE_NEEDED',
            'VISIT_COMPLETION_PENDING', 'VISIT_SUPERVISION_CHECK', 'SECURITY_ALERT', 'NOTICE',
            'TRIAL_ENDING', 'PLAN_CHANGED', 'PAYMENT', 'RETURN_SCHEDULED', 'DELETION_SCHEDULED',
            'SUPPORT_REPLY', 'TERMS_CHANGED', 'CONTRACT_EXPIRY', 'OWNER_TRANSFER',
            'PRIVACY_REQUEST', 'CONTRACT_SCHEDULE_DUE')) NOT VALID;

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

CREATE INDEX ix_contract_payment_transaction_schedule
    ON public.contract_payment_transaction (schedule_id);

CREATE INDEX ix_task_source
    ON public.task (source_id, source_type)
    WHERE source_id IS NOT NULL;
