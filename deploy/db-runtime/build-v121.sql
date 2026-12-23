-- 한 세션에서 V121 동시 색인 생성과 실패 후 재시도를 직렬화한다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_office_name_lists.v121', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN ('ix_property_office_name_active', 'ix_property_office_name_archived')
  AND c.relnamespace = 'public'::regnamespace
  AND i.indrelid = 'public.property'::regclass
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_active
    ON public.property (office_id, name, id DESC)
    WHERE deleted_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_archived
    ON public.property (office_id, name, id DESC)
    WHERE deleted_at IS NOT NULL;

SELECT pg_advisory_unlock(hashtextextended('sairo.property_office_name_lists.v121', 0));
