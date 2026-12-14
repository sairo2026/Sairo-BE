ALTER TABLE guest_privacy_followup
    DROP CONSTRAINT guest_privacy_followup_action_check,
    DROP CONSTRAINT guest_privacy_followup_check,
    ADD COLUMN result_due_at timestamptz,
    ADD CONSTRAINT guest_privacy_followup_action_check CHECK (
        action IN ('FORWARD_OWNER', 'LATE_OWNER', 'FINAL_OWNER', 'LATE_REQUESTER',
                   'DUE_REQUESTER', 'RESULT_DUE_REQUESTER')),
    ADD CONSTRAINT guest_privacy_followup_notified_owner_count_check CHECK (
        (action IN ('FORWARD_OWNER', 'LATE_OWNER', 'FINAL_OWNER') AND notified_owner_count > 0)
        OR (action IN ('LATE_REQUESTER', 'DUE_REQUESTER', 'RESULT_DUE_REQUESTER')
            AND notified_owner_count = 0)),
    ADD CONSTRAINT guest_privacy_followup_result_due_check CHECK (
        (action = 'RESULT_DUE_REQUESTER' AND result_due_at IS NOT NULL
            AND result_due_at >= scheduled_at)
        OR (action <> 'RESULT_DUE_REQUESTER' AND result_due_at IS NULL));

ALTER TABLE guest_privacy_notice_confirmation
    DROP CONSTRAINT guest_privacy_notice_confirmation_action_check,
    ADD COLUMN notice_outcome text,
    ADD COLUMN delay_reason text,
    ADD COLUMN extended_due_at timestamptz,
    ADD CONSTRAINT guest_privacy_notice_confirmation_action_check CHECK (
        action IN ('LATE_REQUESTER', 'DUE_REQUESTER', 'RESULT_DUE_REQUESTER')),
    ADD CONSTRAINT guest_privacy_notice_confirmation_result_check CHECK (
        (action <> 'RESULT_DUE_REQUESTER'
            AND notice_outcome IS NULL AND delay_reason IS NULL AND extended_due_at IS NULL)
        OR (action = 'RESULT_DUE_REQUESTER'
            AND notice_outcome IS NOT NULL AND delay_reason IS NOT NULL
            AND delay_reason IN ('OFFICE_REVIEW','RECORD_COLLECTION','IDENTITY_VERIFICATION','OTHER_DOCUMENTED')
            AND ((notice_outcome = 'PROGRESS' AND extended_due_at IS NULL)
                OR (notice_outcome = 'EXTENSION' AND extended_due_at IS NOT NULL
                    AND extended_due_at > notified_at))));

CREATE VIEW guest_privacy_unconfirmed_notice AS
SELECT f.intake_id, f.privacy_request_id, f.action, f.scheduled_at, f.result_due_at, i.contact_channel,
       CASE WHEN f.action = 'DUE_REQUESTER' THEN (
           SELECT c.extended_due_at
           FROM guest_privacy_followup result
           JOIN guest_privacy_notice_confirmation c
             ON c.intake_id = result.intake_id AND c.action = result.action
           WHERE result.intake_id = f.intake_id AND result.action = 'RESULT_DUE_REQUESTER'
             AND c.notified_at <= result.result_due_at AND c.notice_outcome = 'EXTENSION'
             AND c.extended_due_at > f.scheduled_at
       ) END AS suppress_until
FROM guest_privacy_followup f
JOIN legal_guest_privacy_intake i ON i.id = f.intake_id
    AND i.office_id = f.office_id AND i.privacy_request_id = f.privacy_request_id
JOIN privacy_request r ON r.id = f.privacy_request_id AND r.office_id = f.office_id
WHERE f.action IN ('LATE_REQUESTER', 'DUE_REQUESTER', 'RESULT_DUE_REQUESTER')
  AND i.status = 'CONVERTED' AND i.verification_status = 'VERIFIED'
  AND i.contact_encrypted IS NOT NULL
  AND r.status IN ('RECEIVED', 'FORWARDED', 'WAITING_FOR_INFO', 'REVIEWING')
  AND NOT EXISTS (
      SELECT 1 FROM guest_privacy_notice_confirmation c
      WHERE c.intake_id = f.intake_id AND c.action = f.action);
