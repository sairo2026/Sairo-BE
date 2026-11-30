ALTER TABLE refund_request ADD COLUMN pg_requested_at TIMESTAMPTZ;
COMMENT ON COLUMN refund_request.pg_requested_at IS '마지막 PG 취소 요청 시각. 확인 중 환불을 PG 조회로 확정할 때 취소가 늦게 반영될 여유 시간을 재는 기준이다. 이전 기록은 비어 있다';
