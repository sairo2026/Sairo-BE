CREATE INDEX ix_visit_coordination_office_updated ON visit_coordination (office_id, updated_at DESC, id DESC);

COMMENT ON INDEX ix_visit_coordination_office_updated IS '방문 조율 목록의 기본 정렬인 수정 시각 내림차순을 사무소 단위로 정렬 없이 바로 읽는 인덱스다';
