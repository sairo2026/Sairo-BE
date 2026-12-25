-- V125 사무소 단위 실결제 개방 이력 표의 실행 권한. 추가만 가능한 이력이라 회원 런타임에는 가드 판정에 필요한 세 열의 조회만, 운영자 런타임에는 조회·추가와 번호표 사용만 주고 수정·삭제 권한은 어느 런타임에도 주지 않는다.
BEGIN;
REVOKE ALL ON TABLE public.billing_live_office_opening_event
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT (id, office_id, action) ON TABLE public.billing_live_office_opening_event
    TO sairo_member_runtime;
GRANT SELECT, INSERT ON TABLE public.billing_live_office_opening_event TO sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.billing_live_office_opening_event_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.billing_live_office_opening_event_id_seq TO sairo_operator_runtime;
COMMIT;
