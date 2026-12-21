-- 홈 오늘 방문과 날짜별 달력 방문을 예정 시각·id 순으로 앞쪽만 읽고, 전체 건수는 색인만 읽어 센다.
-- 일정 행은 사무소·예정 시각·id 순서와 결과·조정 id를, 조정 행은 id로 사무소·상태·담당자를 색인에서 바로 얻는다.
-- 사무소 전체 오늘 방문 건수는 일정마다 조정을 찾지 않고, 그 사무소의 취소 조정 id만 담은 작은 색인으로 뺀다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE INDEX ix_visit_schedule_item_office_start_id
    ON public.visit_schedule_item (office_id, scheduled_start_at, id)
    INCLUDE (result, coordination_id);

CREATE INDEX ix_visit_coordination_id_scope
    ON public.visit_coordination (id)
    INCLUDE (office_id, status, manager_membership_id);

CREATE INDEX ix_visit_coordination_office_cancelled
    ON public.visit_coordination (office_id, id)
    WHERE status = 'CANCELLED';
