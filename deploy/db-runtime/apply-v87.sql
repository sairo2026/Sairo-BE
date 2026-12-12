REVOKE ALL ON TABLE public.billing_general_flat_rate_evidence FROM PUBLIC;
REVOKE ALL ON SEQUENCE public.billing_general_flat_rate_evidence_id_seq FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.billing_general_flat_rate_evidence TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.billing_general_flat_rate_evidence_id_seq TO sairo_member_runtime;
GRANT SELECT ON TABLE public.billing_general_flat_rate_evidence TO sairo_operator_runtime;
