-- V121을 되돌린다. V120까지만 아는 앱은 현장 확인 승인 표를 쓰지 않는다.
-- 현장 확인 기록이나 승인 기록이 한 건이라도 있으면 되돌리기를 거부한다. 불변 근거 기록을 조용히 없애지 않기 위해서다.
-- 실행 뒤 flyway_schema_history의 121 행을 별도 절차로 지운다. 지우지 않으면 deploy.sh가 이전 이미지를 'exceeds the target runtime coverage'로 거부하고,
-- 새 이미지를 다시 배포해도 V121이 이미 적용된 것으로 보여 다시 적용되지 않은 채 객체가 없는 상태로 남는다.
-- 순서: 하한 파일(minimum-runtime-schema)이 이미지의 적용 범위보다 높으면 deploy.sh가 이력 검사보다 먼저 이전 이미지를 거부한다.
-- 이 SQL은 배포 호스트의 minimum-runtime-schema 하한 파일과 flyway_schema_history 표 설명의 sairo-split-grants-through 표지를 바꾸지 않는다.
BEGIN;
SET LOCAL lock_timeout = '3s';
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.office_registration_onsite_check)
        OR EXISTS (SELECT FROM public.office_registration_onsite_approval)
        OR EXISTS (SELECT FROM public.office_onsite_designation WHERE status = 'CONSUMED') THEN
        RAISE EXCEPTION 'V121 records exist; refusing to drop the immutable onsite approval evidence';
    END IF;
END;
$$;
DROP TABLE public.office_registration_onsite_approval;
DROP TABLE public.office_registration_onsite_check;
DROP TABLE public.office_onsite_designation;
DROP FUNCTION public.reject_office_onsite_record_mutation();
DROP FUNCTION public.guard_office_onsite_designation();
COMMIT;
