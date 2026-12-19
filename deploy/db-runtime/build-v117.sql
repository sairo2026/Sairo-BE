-- 한 세션에서 V117 동시 색인 생성과 실패 후 재시도를 직렬화한다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.customer_role_relation_count.v117', 0));

SELECT 'DROP INDEX CONCURRENTLY public.ix_customer_without_role_relation_count'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_customer_without_role_relation_count')
  AND indrelid = 'public.customer'::regclass AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_without_role_relation_count
    ON public.customer (office_id, id)
    WHERE NOT has_role_relation AND deleted_at IS NULL;

SELECT pg_advisory_unlock(hashtextextended('sairo.customer_role_relation_count.v117', 0));
