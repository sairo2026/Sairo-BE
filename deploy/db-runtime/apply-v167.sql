BEGIN;
REVOKE ALL ON TABLE public.billing_flat_rate_contract_closure
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON public.billing_flat_rate_contract_closure TO sairo_member_runtime;
GRANT SELECT ON public.billing_flat_rate_contract_closure TO sairo_operator_runtime;
COMMIT;
