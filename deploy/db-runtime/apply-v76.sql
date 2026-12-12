-- V76 사무소 재위탁 동의 이력 테이블의 실행 권한. 추가만 가능한 증거라 수정 권한은 주지 않고,
-- 회원 런타임에는 삭제 권한도 주지 않는다. 보관 기간이 지난 기록의 파기는 운영자 런타임만 한다.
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

REVOKE ALL ON TABLE public.office_subprocessing_consent_event
FROM sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.office_subprocessing_consent_event TO sairo_member_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.office_subprocessing_consent_event TO sairo_operator_runtime;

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
           OR has_table_privilege(runtime.role_name, 'public.office_subprocessing_consent_event', 'UPDATE')
           OR has_table_privilege(runtime.role_name, 'public.office_subprocessing_consent_event',
                                  'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) THEN
        RAISE EXCEPTION 'Unexpected privilege on office_subprocessing_consent_event';
    END IF;
END;
$$;

DO $$
BEGIN
    IF has_table_privilege('sairo_member_runtime', 'public.office_subprocessing_consent_event', 'DELETE')
       OR NOT has_table_privilege('sairo_operator_runtime', 'public.office_subprocessing_consent_event', 'DELETE') THEN
        RAISE EXCEPTION 'Only the operator runtime may delete office_subprocessing_consent_event';
    END IF;
END;
$$;

COMMIT;