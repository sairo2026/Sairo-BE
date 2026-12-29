SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE public.task
    DROP CONSTRAINT task_source_type_check,
    ADD CONSTRAINT task_source_type_check CHECK (
        source_type IN ('MANUAL', 'VISIT', 'CONTRACT_BALANCE', 'CONTRACT_MATURITY',
                        'CONTRACT_INTERIM', 'CONTRACT_MOVE_IN')) NOT VALID;
ALTER TABLE public.task VALIDATE CONSTRAINT task_source_type_check;

ALTER TABLE public.notification
    DROP CONSTRAINT notification_notification_type_check,
    ADD CONSTRAINT notification_notification_type_check CHECK (
        notification_type IN ('OFFICE_REVIEW', 'MEMBERSHIP_APPROVAL_NEEDED', 'INVITATION',
            'ASSIGNEE_CHANGED', 'VISIT_SCHEDULED', 'VISIT_CONFIRMED', 'VISIT_RESCHEDULE_NEEDED',
            'VISIT_COMPLETION_PENDING', 'VISIT_SUPERVISION_CHECK', 'SECURITY_ALERT', 'NOTICE',
            'TRIAL_ENDING', 'PLAN_CHANGED', 'PAYMENT', 'RETURN_SCHEDULED', 'DELETION_SCHEDULED',
            'SUPPORT_REPLY', 'TERMS_CHANGED', 'CONTRACT_EXPIRY', 'OWNER_TRANSFER',
            'PRIVACY_REQUEST', 'CONTRACT_SCHEDULE_DUE')) NOT VALID;
ALTER TABLE public.notification VALIDATE CONSTRAINT notification_notification_type_check;
