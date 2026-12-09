-- V64 방문 연락 기록 테이블의 실행 권한. 추가만 가능한 기록이라 수정 권한은 주지 않는다.
-- 삭제는 사무소 데이터 파기와 시연 초기화가 쓴다.
BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '64'
    ) THEN
        RAISE EXCEPTION 'V64 must be installed before granting access';
    END IF;
END;
$$;

GRANT SELECT, INSERT, DELETE ON TABLE public.visit_contact_record
TO sairo_member_runtime, sairo_operator_runtime;

DO $$
DECLARE
    sequence_name text;
BEGIN
    SELECT pg_get_serial_sequence('public.visit_contact_record', 'id') INTO sequence_name;
    EXECUTE format('GRANT USAGE ON SEQUENCE %s TO sairo_member_runtime, sairo_operator_runtime',
                   sequence_name);
END;
$$;

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) runtime(role_name)
        WHERE NOT has_table_privilege(runtime.role_name, 'public.visit_contact_record', 'SELECT')
           OR NOT has_table_privilege(runtime.role_name, 'public.visit_contact_record', 'INSERT')
           OR NOT has_table_privilege(runtime.role_name, 'public.visit_contact_record', 'DELETE')
           OR has_table_privilege(runtime.role_name, 'public.visit_contact_record', 'UPDATE')
           OR has_table_privilege(runtime.role_name, 'public.visit_contact_record',
                                  'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) THEN
        RAISE EXCEPTION 'Unexpected privilege on visit_contact_record';
    END IF;
END;
$$;

COMMIT;