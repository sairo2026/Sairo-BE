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
GRANT SELECT ON public.billing_withdrawal_original_hold TO sairo_operator_runtime;

REVOKE ALL ON TABLE public.billing_withdrawal_operational_closed
    FROM PUBLIC, sairo_operator_runtime, sairo_member_runtime;
REVOKE ALL ON TABLE public.billing_withdrawal_parent_retention_pending
    FROM PUBLIC, sairo_operator_runtime, sairo_member_runtime;
GRANT SELECT (refund_id) ON public.billing_withdrawal_parent_retention_pending
    TO sairo_member_runtime, sairo_operator_runtime;

REVOKE ALL ON FUNCTION public.sairo_purge_withdrawal_originals()
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT EXECUTE ON FUNCTION public.sairo_purge_withdrawal_originals() TO sairo_operator_runtime;
REVOKE ALL ON FUNCTION public.sairo_release_withdrawal_original_hold(bigint, uuid, bigint)
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT EXECUTE ON FUNCTION public.sairo_release_withdrawal_original_hold(bigint, uuid, bigint)
    TO sairo_operator_runtime;
REVOKE ALL ON FUNCTION public.sairo_place_withdrawal_original_hold(bigint, uuid, bigint, text, timestamptz)
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT EXECUTE ON FUNCTION public.sairo_place_withdrawal_original_hold(bigint, uuid, bigint, text, timestamptz)
    TO sairo_operator_runtime;

COMMIT;
