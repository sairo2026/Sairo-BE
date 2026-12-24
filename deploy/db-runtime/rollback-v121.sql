-- 실행 뒤 flyway_schema_history의 121 행을 별도 절차로 지워야 새 이미지 배포 때 V121이 다시 적용된다.
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP INDEX IF EXISTS public.ix_office_search_name_trgm;
DROP INDEX IF EXISTS public.ix_office_search_address_trgm;
DROP INDEX IF EXISTS public.ix_office_search_authority_trgm;
DROP INDEX IF EXISTS public.ix_office_search_business_number;
DROP INDEX IF EXISTS public.ix_office_search_license_number;
COMMIT;
