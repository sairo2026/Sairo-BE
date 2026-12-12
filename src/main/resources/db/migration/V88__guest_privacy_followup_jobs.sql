ALTER TABLE notification DROP CONSTRAINT notification_notification_type_check;

ALTER TABLE notification ADD CONSTRAINT notification_notification_type_check CHECK (
    notification_type IN ('OFFICE_REVIEW','MEMBERSHIP_APPROVAL_NEEDED','INVITATION','ASSIGNEE_CHANGED',
      'VISIT_SCHEDULED','VISIT_CONFIRMED','VISIT_RESCHEDULE_NEEDED','VISIT_COMPLETION_PENDING',
      'VISIT_SUPERVISION_CHECK','SECURITY_ALERT','NOTICE','TRIAL_ENDING','PLAN_CHANGED','PAYMENT',
      'RETURN_SCHEDULED','DELETION_SCHEDULED','SUPPORT_REPLY','TERMS_CHANGED','CONTRACT_EXPIRY',
      'OWNER_TRANSFER','PRIVACY_REQUEST'));

CREATE TABLE guest_privacy_followup (
    intake_id bigint REFERENCES legal_guest_privacy_intake(id) ON DELETE CASCADE,
    privacy_request_id bigint NOT NULL REFERENCES privacy_request(id) ON DELETE CASCADE,
    office_id bigint NOT NULL REFERENCES office(id),
    action text CHECK (action IN ('FORWARD_OWNER','LATE_OWNER','FINAL_OWNER',
                                  'LATE_REQUESTER','DUE_REQUESTER')),
    scheduled_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL,
    notified_owner_count integer NOT NULL CHECK (
      (action IN ('FORWARD_OWNER','LATE_OWNER','FINAL_OWNER') AND notified_owner_count > 0)
        OR (action IN ('LATE_REQUESTER','DUE_REQUESTER') AND notified_owner_count = 0)),
    PRIMARY KEY (intake_id, action),
    CHECK (recorded_at >= scheduled_at)
);

CREATE TABLE guest_privacy_notice_confirmation (
    intake_id bigint,
    action text CHECK (action IN ('LATE_REQUESTER', 'DUE_REQUESTER')),
    operator_id bigint NOT NULL REFERENCES operator_account(id),
    channel text NOT NULL CHECK (channel IN ('EMAIL', 'PHONE')),
    notified_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL CHECK (recorded_at >= notified_at),
    PRIMARY KEY (intake_id, action),
    FOREIGN KEY (intake_id, action) REFERENCES guest_privacy_followup(intake_id, action)
        ON DELETE CASCADE
);

CREATE INDEX ix_guest_privacy_followup_request ON guest_privacy_followup(privacy_request_id);
