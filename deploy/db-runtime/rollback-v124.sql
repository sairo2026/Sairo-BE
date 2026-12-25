-- V124를 되돌린다. 비회원 링크 동의 문구 두 항목과 개정된 고지 1.1 두 항목 행을 카탈로그에서 지운다. 표·열은 바뀌지 않았으므로 V123 상태는 그대로이고 V123까지만 아는 앱이 동작한다.
-- 이 네 행을 가리키는 동의·고지 확인 기록(consent_guest_notice_ack)이 한 건이라도 있으면 외래키 때문에 지울 수 없고, 증빙 기록을 지우는 되돌리기는 하지 않으므로 오류로 멈춘다.
-- 실행 뒤 flyway_schema_history의 124 행을 별도 절차로 지운다. 지우지 않으면 deploy.sh가 이전 이미지를 'exceeds the target runtime coverage'로 거부하고,
-- 새 이미지를 다시 배포해도 V124가 이미 적용된 것으로 보여 다시 적용되지 않은 채 행이 없는 상태로 남는다.
-- 순서: 하한 파일(minimum-runtime-schema)이 이미지의 적용 범위보다 높으면 deploy.sh가 이력 검사보다 먼저 거부한다. 이 SQL은 하한 파일과 sairo-split-grants-through 표지를 바꾸지 않는다.
-- 이전 이미지를 배포하려면 하한 파일을 사전에 낮추고 이력을 지운 뒤 split-apply.sh apply로 표지를 다시 맞춰야 한다(코드 대조, 운영에서 시험된 적 없음).
BEGIN;
SET LOCAL lock_timeout = '3s';
DO $$
BEGIN
    IF EXISTS (
        SELECT FROM public.consent_guest_notice_ack
        WHERE terms_code IN ('GUEST_LINK_CONSENT_CUSTOMER', 'GUEST_LINK_CONSENT_APPROVER')
           OR (terms_code IN ('GUEST_LINK_NOTICE_CUSTOMER', 'GUEST_LINK_NOTICE_APPROVER')
               AND terms_version = '1.1')
    ) THEN
        RAISE EXCEPTION 'V124 rollback refused: guest link consent or notice 1.1 records exist';
    END IF;
END
$$;
DELETE FROM public.terms_catalog
WHERE (terms_code IN ('GUEST_LINK_CONSENT_CUSTOMER', 'GUEST_LINK_CONSENT_APPROVER')
       AND terms_version = '1.0')
   OR (terms_code IN ('GUEST_LINK_NOTICE_CUSTOMER', 'GUEST_LINK_NOTICE_APPROVER')
       AND terms_version = '1.1');
COMMIT;
