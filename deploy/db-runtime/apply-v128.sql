-- V128 모바일 기기 표의 실행 권한. 회원 런타임에는 등록·조회·갱신·삭제와 번호표 사용을, 운영자 런타임에는 전체 세션 종료 때 사용자 기기를 지우는 삭제와 그 조건 열(user_id) 조회만 준다.
BEGIN;
REVOKE ALL ON TABLE public.mobile_device
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.mobile_device TO sairo_member_runtime;
GRANT SELECT (user_id), DELETE ON TABLE public.mobile_device TO sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.mobile_device_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.mobile_device_id_seq TO sairo_member_runtime;
COMMIT;
