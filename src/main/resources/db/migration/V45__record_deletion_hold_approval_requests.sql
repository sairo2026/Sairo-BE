ALTER TABLE deletion_queue
    ADD COLUMN hold_requested_by_operator_id BIGINT REFERENCES operator_account(id),
    ADD COLUMN hold_requested_approver_id BIGINT REFERENCES operator_account(id),
    ADD COLUMN hold_request_version BIGINT,
    ADD CONSTRAINT ck_deletion_hold_request CHECK (
        (hold_request_version IS NULL AND hold_requested_by_operator_id IS NULL AND hold_requested_approver_id IS NULL)
        OR (hold_request_version IS NOT NULL AND hold_request_version > 0 AND hold_requested_by_operator_id IS NOT NULL
            AND hold_requested_approver_id IS NOT NULL
            AND hold_requested_by_operator_id <> hold_requested_approver_id
            AND exclusion_reason IS NOT NULL AND hold_expires_at IS NOT NULL AND exclusion_reviewed_at IS NOT NULL)
    );

COMMENT ON COLUMN deletion_queue.hold_requested_by_operator_id IS '보존 예외 요청을 등록한 운영자';
COMMENT ON COLUMN deletion_queue.hold_requested_approver_id IS '별도로 승인해야 하는 개인정보담당 운영자';
COMMENT ON COLUMN deletion_queue.hold_request_version IS '다른 요청을 실수로 승인하지 않게 확인하는 요청 버전';
