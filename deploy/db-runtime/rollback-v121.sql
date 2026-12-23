-- V121을 되돌린다. 매물 이름순 색인 두 개를 지운다. V120 상태는 유지되며 V120까지만 아는 앱이 그대로 동작한다.
-- 실행 뒤 flyway_schema_history의 121 행을 별도 절차로 지운다. 지우지 않으면 deploy.sh가 V120 이미지를 'exceeds the target runtime coverage'로 거부하고,
-- 새 이미지를 다시 배포해도 V121이 이미 적용된 것으로 보여 다시 적용되지 않은 채 색인이 없는 상태로 남는다.
-- 이 SQL은 minimum-runtime-schema 하한 파일과 sairo-split-grants-through 표지를 바꾸지 않는다. 이전 이미지를 배포하려면 하한 파일을 사람이 낮추고,
-- 이력을 지운 뒤 split-apply.sh apply로 표지를 다시 맞춰야 한다(deploy.sh 코드 대조, 운영에서 시험된 적 없음).
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP INDEX IF EXISTS public.ix_property_office_name_active;
DROP INDEX IF EXISTS public.ix_property_office_name_archived;
COMMIT;
