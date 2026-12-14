BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '95'
    ) THEN
        RAISE EXCEPTION 'V95 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.enterprise_lead_response
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT (lead_id, responded_at) ON public.enterprise_lead_response TO sairo_member_runtime;
GRANT SELECT, INSERT ON public.enterprise_lead_response TO sairo_operator_runtime;

COMMIT;
