BEGIN;
REVOKE ALL ON TABLE public.customer_phone_digit_count, public.customer_phone_digit_pending,
    public.customer_phone_digit_transaction_delta
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT ON TABLE public.customer_phone_digit_count,
    public.customer_phone_digit_transaction_delta TO sairo_member_runtime;
COMMIT;
