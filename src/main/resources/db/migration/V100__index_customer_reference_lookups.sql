-- 고객 상세·수정·삭제와 반입 취소가 고객별 연결 기록을 표 전체 탐색 없이 확인한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';

CREATE INDEX ix_customer_consultation_customer
    ON public.customer_consultation (customer_id, occurred_at DESC, id DESC);

CREATE INDEX ix_visit_coordination_customer
    ON public.visit_coordination (customer_id);

CREATE INDEX ix_contract_party_customer
    ON public.contract_party (customer_id)
    WHERE customer_id IS NOT NULL;

CREATE INDEX ix_task_related_customer
    ON public.task (related_customer_id)
    WHERE related_customer_id IS NOT NULL;
