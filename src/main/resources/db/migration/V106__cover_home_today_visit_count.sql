-- 홈 오늘 방문 전체 건수를 일정 색인과 조정 색인만 읽어 센다.
-- 일정 행은 사무소·예정 시각 범위에서 결과와 조정 id를, 조정 행은 id로 사무소·상태·담당자를 색인에서 바로 얻는다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE INDEX ix_visit_schedule_item_office_start_coordination
    ON public.visit_schedule_item (office_id, scheduled_start_at)
    INCLUDE (result, coordination_id);

CREATE INDEX ix_visit_coordination_id_scope
    ON public.visit_coordination (id)
    INCLUDE (office_id, status, manager_membership_id);
