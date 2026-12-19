BEGIN;
REVOKE ALL ON TABLE public.customer_exact_phone_pair
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT ON TABLE public.customer_exact_phone_pair TO sairo_member_runtime;
COMMIT;
