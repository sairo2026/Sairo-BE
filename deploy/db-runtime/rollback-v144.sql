-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V144 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.export_schedule, public.export_job, public.export_audit_event,
    public.notification IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.export_schedule)
        OR EXISTS (SELECT FROM public.export_job WHERE scheduled_for IS NOT NULL)
        OR EXISTS (SELECT FROM public.export_audit_event
                   WHERE action IN ('SCHEDULED', 'RETRIED', 'SCHEDULE_SAVED', 'SCHEDULE_STOPPED'))
        OR EXISTS (SELECT FROM public.notification
                   WHERE notification_type IN ('CONTRACT_SCHEDULE_DUE', 'COBROKERAGE',
                                               'MEMBERSHIP_RESULT', 'EXPORT_SCHEDULE')) THEN
        RAISE EXCEPTION 'V144 export schedule data exists, preserve the schema';
    END IF;
END $$;

DROP TABLE public.export_schedule RESTRICT;
ALTER TABLE public.export_job DROP COLUMN scheduled_for;
ALTER TABLE public.export_audit_event
    DROP CONSTRAINT ck_export_audit_event_job,
    DROP CONSTRAINT export_audit_event_action_check,
    ADD CONSTRAINT export_audit_event_action_check
        CHECK (action IN ('REQUESTED', 'COMPLETED', 'FAILED', 'PERMISSION_REVOKED', 'CANCELLED',
                          'DOWNLOAD_ISSUED', 'FILE_DELETED')),
    ALTER COLUMN export_job_id SET NOT NULL;
ALTER TABLE public.notification
    DROP CONSTRAINT notification_notification_type_check,
    ADD CONSTRAINT notification_notification_type_check CHECK (
        notification_type IN (
            'OFFICE_REVIEW', 'MEMBERSHIP_APPROVAL_NEEDED', 'INVITATION', 'ASSIGNEE_CHANGED',
            'VISIT_SCHEDULED', 'VISIT_CONFIRMED', 'VISIT_RESCHEDULE_NEEDED', 'VISIT_COMPLETION_PENDING',
            'VISIT_SUPERVISION_CHECK', 'SECURITY_ALERT', 'NOTICE', 'TRIAL_ENDING', 'PLAN_CHANGED', 'PAYMENT',
            'RETURN_SCHEDULED', 'DELETION_SCHEDULED', 'SUPPORT_REPLY', 'TERMS_CHANGED', 'CONTRACT_EXPIRY',
            'OWNER_TRANSFER', 'PRIVACY_REQUEST'));
COMMIT;
