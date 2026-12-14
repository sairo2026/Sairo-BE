BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '97'
    ) THEN
        RAISE EXCEPTION 'V97 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.guest_privacy_unconfirmed_notice
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT (scheduled_at, suppress_until) ON public.guest_privacy_unconfirmed_notice
    TO sairo_member_runtime;
GRANT SELECT ON public.guest_privacy_unconfirmed_notice TO sairo_operator_runtime;

COMMIT;
