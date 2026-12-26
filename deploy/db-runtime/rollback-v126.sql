-- 실행 뒤 flyway_schema_history의 126 행을 별도 절차로 지워야 새 이미지 배포 때 V126이 다시 적용된다.
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP INDEX IF EXISTS public.ix_property_address_detail_key_trgm;
COMMIT;
