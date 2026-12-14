BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '98'
    ) THEN
        RAISE EXCEPTION 'V98 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.billing_withdrawal_original, public.billing_withdrawal_original_hold,
    public.billing_withdrawal_original_review, public.billing_withdrawal_retention_schedule FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;

GRANT SELECT, INSERT ON public.billing_withdrawal_original TO sairo_operator_runtime;
GRANT UPDATE (revoked_at) ON public.billing_withdrawal_original TO sairo_operator_runtime;
GRANT SELECT, INSERT ON public.billing_withdrawal_original_review TO sairo_operator_runtime;
GRANT SELECT ON public.billing_withdrawal_retention_schedule TO sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE (operator_id, reason, reviewed_at, hold_until)
    ON public.billing_withdrawal_original_hold TO sairo_operator_runtime;

GRANT SELECT (id, retention_due_at, purged_at, retention_basis_original_id),
    UPDATE (encrypted_original, purged_at)
    ON public.billing_withdrawal_original TO sairo_member_runtime;
GRANT SELECT (original_id, hold_until)
    ON public.billing_withdrawal_original_hold TO sairo_member_runtime;

REVOKE ALL ON TABLE public.billing_withdrawal_operational_closed
    FROM PUBLIC, sairo_operator_runtime, sairo_member_runtime;
GRANT SELECT ON public.billing_withdrawal_operational_closed TO sairo_member_runtime;

COMMIT;
