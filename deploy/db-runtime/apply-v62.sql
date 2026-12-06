-- V62 대표 권한 함수의 실행 권한. 새 테이블·컬럼은 없다.
-- 활성 대표 확인 함수는 결정자 검사 트리거가 부르므로 두 실행 계정 모두 실행한다.
-- 대표 지정·회수 함수는 운영 실행 계정만, 최초 지정 함수와 자격 확인 함수는 어떤 실행 계정도 실행하지 않는다.
BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '62'
    ) THEN
        RAISE EXCEPTION 'V62 must be installed before granting access';
    END IF;
END;
$$;

GRANT EXECUTE ON FUNCTION public.ops_is_active_representative(bigint)
    TO sairo_member_runtime, sairo_operator_runtime;
GRANT EXECUTE ON FUNCTION
    public.ops_grant_representative(bigint, bigint, text),
    public.ops_revoke_representative(bigint, bigint, text)
    TO sairo_operator_runtime;
REVOKE ALL ON FUNCTION
    public.ops_grant_representative(bigint, bigint, text),
    public.ops_revoke_representative(bigint, bigint, text)
    FROM sairo_member_runtime;
REVOKE ALL ON FUNCTION
    public.ops_assign_representative(bigint, text, text),
    public.ops_representative_eligible(bigint)
    FROM sairo_member_runtime, sairo_operator_runtime;

DO $$
BEGIN
    IF NOT has_function_privilege('sairo_member_runtime',
           'public.ops_is_active_representative(bigint)', 'EXECUTE')
       OR NOT has_function_privilege('sairo_operator_runtime',
           'public.ops_is_active_representative(bigint)', 'EXECUTE')
       OR NOT has_function_privilege('sairo_operator_runtime',
           'public.ops_grant_representative(bigint, bigint, text)', 'EXECUTE')
       OR NOT has_function_privilege('sairo_operator_runtime',
           'public.ops_revoke_representative(bigint, bigint, text)', 'EXECUTE')
       OR has_function_privilege('sairo_member_runtime',
           'public.ops_grant_representative(bigint, bigint, text)', 'EXECUTE')
       OR has_function_privilege('sairo_member_runtime',
           'public.ops_revoke_representative(bigint, bigint, text)', 'EXECUTE')
       OR EXISTS (
           SELECT FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) runtime(role_name)
           WHERE has_function_privilege(runtime.role_name,
                     'public.ops_assign_representative(bigint, text, text)', 'EXECUTE')
              OR has_function_privilege(runtime.role_name,
                     'public.ops_representative_eligible(bigint)', 'EXECUTE')) THEN
        RAISE EXCEPTION 'Unexpected function privilege on V62 representative functions';
    END IF;
END;
$$;

COMMIT;
