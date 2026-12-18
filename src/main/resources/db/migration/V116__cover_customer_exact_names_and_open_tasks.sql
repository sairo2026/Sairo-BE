-- 정확 건수는 정규화된 이름과 전화 조각만 읽어 원본 고객 행의 반복 접근을 줄인다.
-- 홈과 달력의 미완료 업무를 날짜 순서대로 읽는다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    -- 분리 런타임 배포는 V115 백필과 V116 동시 색인 생성을 스키마 커밋 뒤에 실행한다.
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_customer_exact_visible_name_trgm
            ON public.customer_exact_search_row USING gin (name_folded public.gin_trgm_ops)
            WHERE NOT archived AND NOT merged_member;

        CREATE INDEX ix_task_todo_office_due_cover
            ON public.task (office_id, due_date, due_time, id)
            INCLUDE (title, assignee_membership_id, status, source_type, source_id)
            WHERE status = 'TODO';
    END IF;
END;
$$;
