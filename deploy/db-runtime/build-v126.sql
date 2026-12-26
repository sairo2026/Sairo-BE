\set ON_ERROR_STOP on
-- V126 색인을 배포 전에 미리 만든다. 반드시 psql -X -v ON_ERROR_STOP=1 -f 로 실행하고 종료 코드가 0인지 확인한다.
-- 순서: 1) 이 파일 실행 2) verify-v126-index.sql 출력이 t인지 확인 3) 배포(V126이 색인이 있으면 건너뛰고 이력만 남긴다) 4) verify-v126.sql 출력이 t인지 확인.
-- 잠금을 못 잡거나 어느 문장이 실패하면 그 자리에서 멈추며 색인 DDL로 넘어가지 않는다. 실패해 무효 색인이 남으면 다시 실행할 때 지우고 새로 만든다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_address_detail_search.v126', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname = 'ix_property_address_detail_key_trgm'
  AND c.relnamespace = 'public'::regnamespace
  AND i.indrelid = 'public.property'::regclass
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_address_detail_key_trgm
    ON public.property
    USING gin (lower(regexp_replace(coalesce(address_detail, ''), '\s+', '', 'g')) public.gin_trgm_ops);

SELECT pg_advisory_unlock(hashtextextended('sairo.property_address_detail_search.v126', 0));
