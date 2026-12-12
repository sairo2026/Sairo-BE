BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '87'
    ) THEN
        RAISE EXCEPTION 'V87 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.billing_general_flat_rate_evidence
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.billing_general_flat_rate_evidence_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.billing_general_flat_rate_evidence TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.billing_general_flat_rate_evidence_id_seq TO sairo_member_runtime;
GRANT SELECT ON TABLE public.billing_general_flat_rate_evidence TO sairo_operator_runtime;

COMMIT;
