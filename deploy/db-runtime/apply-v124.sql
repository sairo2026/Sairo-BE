-- V124 비회원 링크 동의 문구 두 항목은 terms_catalog에 행만 더하므로 런타임에 새 권한을 주지 않는다. 기존 표 권한으로 읽고 동의 기록을 남길 수 있는지만 확인한다.
BEGIN;
DO $$
BEGIN
    IF NOT has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'SELECT')
       OR NOT has_table_privilege('sairo_operator_runtime', 'public.terms_catalog', 'SELECT')
       OR NOT has_table_privilege('sairo_member_runtime', 'public.consent_guest_notice_ack', 'INSERT') THEN
        RAISE EXCEPTION 'V124 runtime privilege missing on terms_catalog or consent_guest_notice_ack';
    END IF;
END
$$;
COMMIT;
