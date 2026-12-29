BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '89'
    ) THEN
        RAISE EXCEPTION 'V89 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.application_mail_feedback, public.application_mail_suppression
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE
    ON public.application_mail_feedback, public.application_mail_suppression TO sairo_member_runtime;
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '99'
    ) THEN
        GRANT DELETE ON public.application_mail_feedback, public.application_mail_suppression
            TO sairo_member_runtime;
    END IF;
END;
$$;
GRANT SELECT, INSERT, UPDATE ON public.application_mail_feedback TO sairo_operator_runtime;
GRANT SELECT ON public.application_mail_suppression TO sairo_operator_runtime;

COMMIT;
