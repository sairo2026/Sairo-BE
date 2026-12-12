BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '88'
    ) THEN
        RAISE EXCEPTION 'V88 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.guest_privacy_followup FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.guest_privacy_followup TO sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON TABLE public.guest_privacy_notice_confirmation FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.guest_privacy_notice_confirmation TO sairo_operator_runtime;

COMMIT;
