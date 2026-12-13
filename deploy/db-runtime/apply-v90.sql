BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '90'
    ) THEN
        RAISE EXCEPTION 'V90 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.enterprise_quote_acceptance_evidence
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.enterprise_quote_acceptance_evidence TO sairo_member_runtime;

COMMIT;
