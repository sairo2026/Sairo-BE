-- V103을 되돌린다. 색인만 지우므로 데이터는 바뀌지 않는다. 실행 뒤 Flyway 기록의 103 행은
-- 별도 절차로 정리한다.
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP INDEX IF EXISTS public.ix_customer_office_visible_cover;
COMMIT;
