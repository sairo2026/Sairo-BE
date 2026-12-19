-- 한 세션에서 V116 동시 색인 생성과 실패 후 재시도를 직렬화한다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.customer_exact_visible_names.v116', 0));

SELECT 'DROP INDEX CONCURRENTLY public.ix_customer_exact_visible_name_trgm'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_customer_exact_visible_name_trgm')
  AND indrelid = to_regclass('public.customer_exact_search_row')
  AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_exact_visible_name_trgm
    ON public.customer_exact_search_row USING gin (name_folded public.gin_trgm_ops)
    WHERE NOT archived AND NOT merged_member;

SELECT 'DROP INDEX CONCURRENTLY public.ix_task_todo_office_due_cover'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_task_todo_office_due_cover')
  AND indrelid = to_regclass('public.task')
  AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_todo_office_due_cover
    ON public.task (office_id, due_date, due_time, id)
    INCLUDE (title, assignee_membership_id, status, source_type, source_id)
    WHERE status = 'TODO';

SELECT pg_advisory_unlock(hashtextextended('sairo.customer_exact_visible_names.v116', 0));
