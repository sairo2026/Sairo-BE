-- 한 세션에서 V119 동시 색인 생성과 실패 후 재시도를 직렬화한다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.office_created_at_lists.v119', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN (
        'ix_customer_office_created_active', 'ix_customer_office_created_archived',
        'ix_property_office_created_active', 'ix_property_office_created_archived',
        'ix_customer_office_updated_cover')
  AND c.relnamespace = 'public'::regnamespace
  AND i.indrelid IN ('public.customer'::regclass, 'public.property'::regclass)
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_created_active
    ON public.customer (office_id, created_at DESC, id DESC)
    WHERE deleted_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_created_archived
    ON public.customer (office_id, created_at DESC, id DESC)
    WHERE deleted_at IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_created_active
    ON public.property (office_id, created_at DESC, id DESC)
    WHERE deleted_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_created_archived
    ON public.property (office_id, created_at DESC, id DESC)
    WHERE deleted_at IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_updated_cover
    ON public.customer (office_id, updated_at DESC, id DESC)
    INCLUDE (name, phone, secondary_phone)
    WHERE deleted_at IS NULL;

SELECT pg_advisory_unlock(hashtextextended('sairo.office_created_at_lists.v119', 0));
