-- V76 사무소 재위탁 동의 이력 테이블의 실행 권한. 추가만 가능한 기록이라 수정 권한은 주지 않는다.
-- 삭제는 보관 기간이 지난 기록의 파기와 시연 초기화가 쓴다.
BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '76'
    ) THEN
        RAISE EXCEPTION 'V76 must be installed before granting access';
    END IF;
END;
$$;

GRANT SELECT, INSERT, DELETE ON TABLE public.office_subprocessing_consent_event
TO sairo_member_runtime, sairo_operator_runtime;

DO $$
DECLARE
    sequence_name text;
BEGIN
    SELECT pg_get_serial_sequence('public.office_subprocessing_consent_event', 'id') INTO sequence_name;
    EXECUTE format('GRANT USAGE ON SEQUENCE %s TO sairo_member_runtime, sairo_operator_runtime',
                   sequence_name);
END;
$$;

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) runtime(role_name)
        WHERE NOT has_table_privilege(runtime.role_name, 'public.office_subprocessing_consent_event', 'SELECT')
           OR NOT has_table_privilege(runtime.role_name, 'public.office_subprocessing_consent_event', 'INSERT')
           OR NOT has_table_privilege(runtime.role_name, 'public.office_subprocessing_consent_event', 'DELETE')
           OR has_table_privilege(runtime.role_name, 'public.office_subprocessing_consent_event', 'UPDATE')
           OR has_table_privilege(runtime.role_name, 'public.office_subprocessing_consent_event',
                                  'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) THEN
        RAISE EXCEPTION 'Unexpected privilege on office_subprocessing_consent_event';
    END IF;
END;
$$;

COMMIT;