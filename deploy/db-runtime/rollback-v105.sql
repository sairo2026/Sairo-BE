-- V105를 되돌린다. V104까지만 아는 앱은 병합 이력의 사무소 열과 계약 최신순 색인을 쓰지 않는다.
-- 실행 뒤 Flyway 기록의 105 행은 별도 절차로 정리한다.
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP TRIGGER IF EXISTS customer_merge_log_office ON public.customer_merge_log;
DROP FUNCTION IF EXISTS public.sairo_customer_merge_log_office();
DROP INDEX IF EXISTS public.ix_customer_merge_log_office_primary;
DROP INDEX IF EXISTS public.ix_contract_office_created_active;
ALTER TABLE public.customer_merge_log DROP COLUMN IF EXISTS office_id;
COMMIT;
