-- V127 업무 배정 이력·공동 담당 표의 실행 권한. 회원·운영자 런타임 모두 조회·등록·삭제를 준다(삭제는 사무소 데이터 삭제와 공동 담당 해제용). 이력은 추가만 하므로 수정 권한은 주지 않는다.
BEGIN;
REVOKE ALL ON TABLE public.work_assignment_event, public.work_share
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.work_assignment_event, public.work_share
    TO sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.work_assignment_event_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.work_assignment_event_id_seq
    TO sairo_member_runtime, sairo_operator_runtime;
COMMIT;
