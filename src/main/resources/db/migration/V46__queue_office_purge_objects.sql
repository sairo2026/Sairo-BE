CREATE TABLE office_purge_pending_object (
    office_id BIGINT NOT NULL REFERENCES office(id),
    object_key TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (office_id, object_key)
);

COMMENT ON TABLE office_purge_pending_object IS '업무 행 파기 커밋 뒤 삭제해야 하는 사무소 파일의 작업 목록';
COMMENT ON COLUMN office_purge_pending_object.office_id IS '파기를 실행한 사무소';
COMMENT ON COLUMN office_purge_pending_object.object_key IS '업무 행에서 분리됐고 물리 삭제 확인을 기다리는 객체 키';
COMMENT ON COLUMN office_purge_pending_object.created_at IS '업무 행 파기 트랜잭션에 함께 기록한 시각';
