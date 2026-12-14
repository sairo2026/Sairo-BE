BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '96'
    ) THEN
        RAISE EXCEPTION 'V96 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.billing_legal_withdrawal_case, public.billing_legal_withdrawal_evidence
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.billing_legal_withdrawal_evidence_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON public.billing_legal_withdrawal_case TO sairo_operator_runtime;
GRANT UPDATE (assignee_operator_id, assigned_at) ON public.billing_legal_withdrawal_case
    TO sairo_operator_runtime;
GRANT SELECT, INSERT ON public.billing_legal_withdrawal_evidence TO sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.billing_legal_withdrawal_evidence_id_seq TO sairo_operator_runtime;
GRANT SELECT (refund_id) ON public.billing_legal_withdrawal_case TO sairo_member_runtime;
GRANT SELECT (id, refund_id, refund_due_date, decision) ON public.billing_legal_withdrawal_evidence
    TO sairo_member_runtime;

COMMIT;
