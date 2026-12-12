BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '86'
    ) THEN
        RAISE EXCEPTION 'V86 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.guest_email_delivery_feedback, public.guest_email_suppression
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE
    ON public.guest_email_delivery_feedback, public.guest_email_suppression TO sairo_member_runtime;

COMMIT;
