-- V122 법적 고지·확인 기록 표의 실행 권한. 추가만 가능한 증거라 회원 런타임에는 조회·추가와 번호표 사용만 주고, 수정·삭제 권한은 어느 런타임에도 주지 않는다.
BEGIN;
REVOKE ALL ON TABLE public.legal_notice_confirmation
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.legal_notice_confirmation TO sairo_member_runtime;
REVOKE ALL ON SEQUENCE public.legal_notice_confirmation_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.legal_notice_confirmation_id_seq TO sairo_member_runtime;
COMMIT;
