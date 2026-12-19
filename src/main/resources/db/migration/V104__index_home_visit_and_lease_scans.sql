-- 홈 화면의 오늘 방문 목록과 월간 방문 집계가 방문 일정 표 전체 대신 사무소의 해당 기간 색인 구간만 읽는다.
-- 처리를 기다리는 방문 신청 건수는 사무소의 열린 신청만 읽는다.
-- 임대 만기 임박 건수가 다른 사무소의 만기 계약까지 읽지 않고 사무소 색인 구간만 센다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '60s';
CREATE INDEX ix_visit_schedule_item_office_start
    ON public.visit_schedule_item (office_id, scheduled_start_at)
    INCLUDE (result);
CREATE INDEX ix_contract_office_lease_end_open
    ON public.contract (office_id, lease_end_date)
    WHERE contract_status = 'SIGNED'
      AND deal_type IN ('JEONSE', 'MONTHLY')
      AND duplicate_excluded_at IS NULL;
CREATE INDEX ix_visit_request_office_open
    ON public.visit_request (applicant_office_id, status)
    WHERE status IN ('PENDING', 'REVALIDATION_FAILED', 'TIME_CLOSED');
