-- V121을 되돌린다. V120까지만 아는 앱은 현장 확인 승인 표를 쓰지 않는다.
-- 지정·현장 확인 기록·승인 기록이 상태와 관계없이 한 건이라도 있으면 되돌리기를 거부한다. 불변 근거와 지정 이력을 조용히 없애지 않기 위해서다.
-- 표를 ACCESS EXCLUSIVE로 잠근 뒤에 행을 확인하므로, 되돌리기와 겹친 쓰기 트랜잭션이 먼저 커밋되면 이 SQL은 거부되고 행은 남는다.
-- 실행 뒤 flyway_schema_history의 121 행을 별도 절차로 지운다. 지우지 않으면 deploy.sh가 이전 이미지를 'exceeds the target runtime coverage'로 거부하고,
-- 새 이미지를 다시 배포해도 V121이 이미 적용된 것으로 보여 다시 적용되지 않은 채 객체가 없는 상태로 남는다.
-- 되돌린 뒤 DB 최대 Flyway 버전은 119이고 분리 권한 표지(sairo-split-grants-through)는 121로 남으므로, V119 이미지를 다시 배포하기 전에 split-apply.sh apply로 표지를 다시 맞춘다.
-- 점검 시간에 실행한다. DROP TABLE이 참조 대상 표의 잠금을 요구하므로 승인 트랜잭션과 겹치면 한쪽이 교착 감지로 중단될 수 있다.
-- 순서: 하한 파일(minimum-runtime-schema)이 이미지의 적용 범위보다 높으면 deploy.sh가 이력 검사보다 먼저 이전 이미지를 거부한다.
-- 이 SQL은 배포 호스트의 minimum-runtime-schema 하한 파일과 flyway_schema_history 표 설명의 sairo-split-grants-through 표지를 바꾸지 않는다.
BEGIN;
SET LOCAL lock_timeout = '3s';
-- 세 표를 먼저 ACCESS EXCLUSIVE로 잠가 이미 시작된 쓰기 트랜잭션이 끝난 뒤의 상태를 본다.
-- 잠금보다 먼저 행 존재를 확인하면 그 사이에 커밋된 불변 기록을 모르고 지우게 된다.
LOCK TABLE public.office_onsite_designation, public.office_registration_onsite_check,
    public.office_registration_onsite_approval IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.office_registration_onsite_check)
        OR EXISTS (SELECT FROM public.office_registration_onsite_approval)
        OR EXISTS (SELECT FROM public.office_onsite_designation) THEN
        RAISE EXCEPTION 'V121 records exist; refusing to drop the onsite approval evidence and designations';
    END IF;
END;
$$;
DROP TABLE public.office_registration_onsite_approval;
DROP TABLE public.office_registration_onsite_check;
DROP TABLE public.office_onsite_designation;
DROP FUNCTION public.validate_office_onsite_approval();
DROP FUNCTION public.verify_office_onsite_approval_consumed();
DROP FUNCTION public.validate_office_onsite_check();
DROP FUNCTION public.reject_office_onsite_record_mutation();
DROP FUNCTION public.guard_office_onsite_designation();
COMMIT;
