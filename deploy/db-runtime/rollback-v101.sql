-- V101을 되돌린다. V100까지만 아는 앱은 이 열과 트리거를 쓰지 않는다. 실행 뒤 Flyway 기록의
-- 101 행은 별도 절차로 정리한다.
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP TRIGGER IF EXISTS customer_demand_condition_role_relation ON public.customer_demand_condition;
DROP TRIGGER IF EXISTS property_owner_occupant_role_relation ON public.property_owner_occupant;
DROP FUNCTION IF EXISTS public.sairo_customer_role_relation_changed();
DROP FUNCTION IF EXISTS public.sairo_sync_customer_role_relation(bigint);
DROP INDEX IF EXISTS public.ix_customer_without_role_relation;
ALTER TABLE public.customer DROP COLUMN IF EXISTS has_role_relation;
COMMIT;
