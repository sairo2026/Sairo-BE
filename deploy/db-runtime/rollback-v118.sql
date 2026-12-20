-- V118을 되돌린다. V117까지만 아는 앱은 고객 요약 표를 쓰지 않는다.
-- 반드시 V119 되돌리기(rollback-v119.sql)를 먼저 실행한 뒤 이 파일을 실행한다. 순서가 바뀌면 V119가 복원한 합산 함수가 사라진 표를 참조한다.
-- 실행 뒤 Flyway 기록의 119, 118 행(뒤에서부터)은 별도 절차로 정리하며, 정리하지 않으면 이전 버전 앱의 Flyway 검증이 이력 불일치로 기동을 거부할 수 있다.
BEGIN;
DROP TRIGGER customer_summary_clear ON public.customer;
DROP TRIGGER customer_summary_compact ON public.customer;
DROP TRIGGER customer_summary_sync ON public.customer;
DROP FUNCTION public.sairo_customer_summary_after_statement();
DROP FUNCTION public.sairo_customer_summary_compact(boolean);
DROP FUNCTION public.sairo_customer_summary_sync();
DROP TABLE public.customer_summary_state;
DROP TABLE public.customer_summary_delta;
DROP TABLE public.customer_summary_count;
COMMIT;
