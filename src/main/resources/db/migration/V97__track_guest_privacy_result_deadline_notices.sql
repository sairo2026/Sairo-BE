ALTER TABLE guest_privacy_followup
    DROP CONSTRAINT guest_privacy_followup_action_check,
    DROP CONSTRAINT guest_privacy_followup_check,
    ADD COLUMN result_due_at timestamptz,
    ADD CONSTRAINT guest_privacy_followup_action_check CHECK (
        action IN ('FORWARD_OWNER', 'LATE_OWNER', 'FINAL_OWNER', 'LATE_REQUESTER',
                   'DUE_REQUESTER', 'RESULT_DUE_REQUESTER', 'RESULT_PROGRESS_REQUESTER')),
    ADD CONSTRAINT guest_privacy_followup_notified_owner_count_check CHECK (
        (action IN ('FORWARD_OWNER', 'LATE_OWNER', 'FINAL_OWNER') AND notified_owner_count > 0)
        OR (action IN ('LATE_REQUESTER', 'DUE_REQUESTER', 'RESULT_DUE_REQUESTER', 'RESULT_PROGRESS_REQUESTER')
            AND notified_owner_count = 0)),
    ADD CONSTRAINT guest_privacy_followup_result_due_check CHECK (
        (action IN ('RESULT_DUE_REQUESTER', 'RESULT_PROGRESS_REQUESTER') AND result_due_at IS NOT NULL
            AND result_due_at >= scheduled_at)
        OR (action NOT IN ('RESULT_DUE_REQUESTER', 'RESULT_PROGRESS_REQUESTER') AND result_due_at IS NULL));

ALTER TABLE guest_privacy_notice_confirmation
    DROP CONSTRAINT guest_privacy_notice_confirmation_action_check,
    ADD COLUMN notice_outcome text,
    ADD COLUMN delay_reason text,
    ADD COLUMN extended_due_at timestamptz,
    ADD COLUMN notice_kind text NOT NULL DEFAULT 'GENERAL',
    ADD COLUMN form_code text,
    ADD COLUMN appeal_method_included boolean,
    ADD COLUMN evidence_reference uuid,
    ADD CONSTRAINT guest_privacy_notice_confirmation_action_check CHECK (
        action IN ('LATE_REQUESTER', 'DUE_REQUESTER', 'RESULT_DUE_REQUESTER', 'RESULT_PROGRESS_REQUESTER')),
    ADD CONSTRAINT guest_privacy_notice_confirmation_result_check CHECK (
        (action IN ('LATE_REQUESTER', 'DUE_REQUESTER')
            AND notice_kind = 'GENERAL' AND notice_outcome IS NULL AND delay_reason IS NULL
            AND extended_due_at IS NULL AND form_code IS NULL AND appeal_method_included IS NULL
            AND evidence_reference IS NULL)
        OR (action = 'RESULT_PROGRESS_REQUESTER'
            AND notice_outcome IS NOT DISTINCT FROM 'PROGRESS' AND notice_kind = 'PROGRESS'
            AND delay_reason IS NOT NULL
            AND delay_reason IN ('OFFICE_REVIEW','RECORD_COLLECTION','IDENTITY_VERIFICATION','OTHER_DOCUMENTED')
            AND extended_due_at IS NULL AND form_code IS NULL
            AND appeal_method_included IS NULL AND evidence_reference IS NULL)
        OR (action = 'RESULT_DUE_REQUESTER'
            AND notice_outcome IS NOT DISTINCT FROM 'EXTENSION' AND channel = 'EMAIL'
            AND notice_kind IN ('ACCESS_POSTPONED_ON_TIME','ACCESS_POSTPONEMENT_LATE')
            AND delay_reason IS NOT DISTINCT FROM 'DOCUMENTED_JUSTIFIABLE_GROUND'
            AND extended_due_at IS NOT NULL AND extended_due_at > notified_at
            AND form_code IS NOT DISTINCT FROM 'PIPC_ACCESS_POSTPONEMENT'
            AND appeal_method_included IS TRUE AND evidence_reference IS NOT NULL));

CREATE VIEW guest_privacy_unconfirmed_notice AS
SELECT f.intake_id, f.privacy_request_id, f.action, f.scheduled_at, f.result_due_at, i.contact_channel,
       CASE WHEN f.action = 'RESULT_DUE_REQUESTER' AND r.request_type = 'ACCESS' THEN (
           SELECT c.extended_due_at FROM guest_privacy_notice_confirmation c
           WHERE c.intake_id = f.intake_id AND c.action = f.action
             AND c.notice_kind = 'ACCESS_POSTPONED_ON_TIME'
             AND c.notified_at <= f.result_due_at AND c.recorded_at <= f.result_due_at
             AND c.extended_due_at > f.result_due_at
       ) END AS suppress_until
FROM guest_privacy_followup f
JOIN legal_guest_privacy_intake i ON i.id = f.intake_id
    AND i.office_id = f.office_id AND i.privacy_request_id = f.privacy_request_id
JOIN privacy_request r ON r.id = f.privacy_request_id AND r.office_id = f.office_id
WHERE f.action IN ('LATE_REQUESTER', 'DUE_REQUESTER', 'RESULT_DUE_REQUESTER')
  AND i.status = 'CONVERTED' AND i.verification_status = 'VERIFIED'
  AND i.contact_encrypted IS NOT NULL
  AND r.status IN ('RECEIVED', 'FORWARDED', 'WAITING_FOR_INFO', 'REVIEWING')
  AND (f.action = 'RESULT_DUE_REQUESTER' OR NOT EXISTS (
      SELECT 1 FROM guest_privacy_notice_confirmation c
      WHERE c.intake_id = f.intake_id AND c.action = f.action AND c.notice_kind = 'GENERAL'));
