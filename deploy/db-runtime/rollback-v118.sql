-- V118을 되돌린다. V117까지만 아는 앱은 고객 요약 표를 쓰지 않는다.
-- 반드시 V119 되돌리기(rollback-v119.sql)를 먼저 실행한 뒤 이 파일을 실행한다. 순서가 바뀌면 V119가 복원한 합산 함수가 사라진 표를 참조한다.
-- 실행 뒤 flyway_schema_history의 119, 118 행(뒤에서부터)을 별도 절차로 지운다. 지우지 않으면 deploy.sh가 이전 이미지를 'exceeds the target runtime coverage'로 거부하고,
-- 새 이미지를 다시 배포해도 V118·V119가 이미 적용된 것으로 보여 다시 적용되지 않은 채 객체가 없는 상태로 남는다.
-- 순서: 하한 파일(minimum-runtime-schema)이 이미지의 적용 범위보다 높으면 deploy.sh가 이력 검사보다 먼저 'cannot serve the database runtime schema required by this deployment'로 이전 이미지를 거부한다.
-- 이 SQL은 배포 호스트의 minimum-runtime-schema 하한 파일과 flyway_schema_history 표 설명의 sairo-split-grants-through 표지를 바꾸지 않는다.
-- 이전 이미지를 배포하려면 하한 파일을 사람이 낮추고, 이력을 지운 뒤 split-apply.sh apply로 표지를 다시 맞춰야 한다(deploy.sh 코드 대조, 운영에서 시험된 적 없음).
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
