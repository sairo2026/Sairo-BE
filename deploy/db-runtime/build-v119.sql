-- 한 세션에서 V119 동시 색인 생성과 실패 후 재시도를 직렬화한다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_owner_occupant_links.v119', 0));

SELECT 'DROP INDEX CONCURRENTLY public.ix_property_owner_occupant_property_cover'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_property_owner_occupant_property_cover')
  AND indrelid = 'public.property_owner_occupant'::regclass AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_owner_occupant_property_cover
    ON public.property_owner_occupant (property_id) INCLUDE (office_id, customer_id);

SELECT pg_advisory_unlock(hashtextextended('sairo.property_owner_occupant_links.v119', 0));
