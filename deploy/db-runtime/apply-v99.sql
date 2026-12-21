BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '99'
    ) THEN
        RAISE EXCEPTION 'V99 must be installed before granting access';
    END IF;
END;
$$;

REVOKE DELETE ON TABLE public.application_mail_feedback, public.application_mail_suppression
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON FUNCTION public.sairo_purge_application_mail_feedback()
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT EXECUTE ON FUNCTION public.sairo_purge_application_mail_feedback() TO sairo_operator_runtime;

COMMIT;
