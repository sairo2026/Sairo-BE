-- V65 도입 문의 발송 대기열. 회원은 적재만, 운영자는 발송 상태 조회와 갱신만 한다.
BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '65'
    ) THEN
        RAISE EXCEPTION 'V65 must be installed before granting notification access';
    END IF;
END;
$$;

GRANT INSERT ON public.enterprise_lead_notification TO sairo_member_runtime;
GRANT SELECT, UPDATE ON public.enterprise_lead_notification TO sairo_operator_runtime;

DO $$
BEGIN
    IF NOT has_table_privilege('sairo_member_runtime', 'public.enterprise_lead_notification', 'INSERT')
       OR has_table_privilege('sairo_member_runtime', 'public.enterprise_lead_notification',
                             'SELECT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
       OR NOT has_table_privilege('sairo_operator_runtime', 'public.enterprise_lead_notification', 'SELECT')
       OR NOT has_table_privilege('sairo_operator_runtime', 'public.enterprise_lead_notification', 'UPDATE')
       OR has_table_privilege('sairo_operator_runtime', 'public.enterprise_lead_notification',
                             'INSERT,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN') THEN
        RAISE EXCEPTION 'Unexpected privilege on enterprise_lead_notification';
    END IF;
END;
$$;

COMMIT;
