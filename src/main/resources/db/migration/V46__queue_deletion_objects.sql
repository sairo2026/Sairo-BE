CREATE TABLE deletion_pending_object (
    target_type VARCHAR(50) NOT NULL,
    target_id BIGINT NOT NULL,
    object_key TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (target_type, target_id, object_key)
);

COMMENT ON TABLE deletion_pending_object IS '업무 행 파기 커밋 뒤 삭제해야 하는 파일의 작업 목록';
COMMENT ON COLUMN deletion_pending_object.target_type IS '파기 대상의 유형';
COMMENT ON COLUMN deletion_pending_object.target_id IS '파기 대상의 식별자';
COMMENT ON COLUMN deletion_pending_object.object_key IS '업무 행에서 분리됐고 물리 삭제 확인을 기다리는 객체 키';
COMMENT ON COLUMN deletion_pending_object.created_at IS '업무 행 파기 트랜잭션에 함께 기록한 시각';
