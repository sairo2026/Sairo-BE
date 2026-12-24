-- V122를 되돌린다. 법적 고지·확인 기록 표와 그 방지 트리거·함수를 지운다. V121 상태는 유지되며 V121까지만 아는 앱이 그대로 동작한다.
-- 표가 지워지면 이미 쌓인 확인 기록도 함께 사라지고 되살릴 수 없으므로 실행 전에 필요한 기록을 따로 보관한다. 이 표는 추가만 가능해 정상 경로로는 지울 수 없고 이 파일만 표 전체를 지운다.
-- 실행 뒤 flyway_schema_history의 122 행을 별도 절차로 지운다. 지우지 않으면 deploy.sh가 이전 이미지를 'exceeds the target runtime coverage'로 거부하고,
-- 새 이미지를 다시 배포해도 V122가 이미 적용된 것으로 보여 다시 적용되지 않은 채 표가 없는 상태로 남는다.
-- 순서: 하한 파일(minimum-runtime-schema)이 이미지의 적용 범위보다 높으면 deploy.sh가 이력 검사보다 먼저 거부한다. 이 SQL은 하한 파일과 sairo-split-grants-through 표지를 바꾸지 않는다.
-- 이전 이미지를 배포하려면 하한 파일을 사전에 낮추고 이력을 지운 뒤 split-apply.sh apply로 표지를 다시 맞춰야 한다(코드 대조, 운영에서 시험된 적 없음).
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP TABLE IF EXISTS public.legal_notice_confirmation;
DROP FUNCTION IF EXISTS public.legal_notice_confirmation_guard();
COMMIT;
