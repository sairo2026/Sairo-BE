-- V125를 되돌린다. 사무소 단위 실결제 개방 이력 표와 그 방지 트리거·함수를 지운다. V124 상태는 유지되며 V124까지만 아는 앱이 그대로 동작한다(그 앱은 이 표를 읽지 않는다).
-- 표가 지워지면 DB로 열어 둔 사무소는 모두 닫히고 개방·닫기 이력도 되살릴 수 없다. 실행 전에 이력을 따로 보관하고, 열린 사무소는 OPS 닫기 API로 먼저 닫아 감사 로그(ops_audit_log)에 남긴다.
-- 새 앱(V125를 아는 이미지)이 떠 있는 동안 실행하면 개방 판정 조회가 실패하므로 이전 이미지로 먼저 되돌린 뒤 실행한다.
-- 실행 뒤 flyway_schema_history의 125 행을 별도 절차로 지운다. 지우지 않으면 deploy.sh가 이전 이미지를 'exceeds the target runtime coverage'로 거부하고,
-- 새 이미지를 다시 배포해도 V125가 이미 적용된 것으로 보여 다시 적용되지 않은 채 표가 없는 상태로 남는다.
-- 순서: 하한 파일(minimum-runtime-schema)이 이미지의 적용 범위보다 높으면 deploy.sh가 이력 검사보다 먼저 거부한다. 이 SQL은 하한 파일과 sairo-split-grants-through 표지를 바꾸지 않는다.
-- 이전 이미지를 배포하려면 하한 파일을 사전에 낮추고 이력을 지운 뒤 split-apply.sh apply로 표지를 다시 맞춰야 한다(코드 대조, 운영에서 시험된 적 없음).
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP TABLE IF EXISTS public.billing_live_office_opening_event;
DROP FUNCTION IF EXISTS public.billing_guard_live_office_opening_event();
DROP FUNCTION IF EXISTS public.billing_live_office_open(bigint);
COMMIT;
