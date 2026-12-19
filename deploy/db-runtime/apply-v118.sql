BEGIN;
REVOKE ALL ON TABLE public.customer_summary_count, public.customer_summary_delta,
    public.customer_summary_state FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT ON TABLE public.customer_summary_count, public.customer_summary_delta,
    public.customer_summary_state TO sairo_member_runtime;
COMMIT;
