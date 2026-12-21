BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '121'
    ) THEN
        RAISE EXCEPTION 'V121 must be installed before granting access';
    END IF;
END;
$$;

REVOKE ALL ON TABLE public.office_onsite_designation, public.office_registration_onsite_check,
    public.office_registration_onsite_approval
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.office_onsite_designation_id_seq,
    public.office_registration_onsite_check_id_seq,
    public.office_registration_onsite_approval_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;

GRANT SELECT, INSERT ON public.office_onsite_designation TO sairo_operator_runtime;
GRANT UPDATE (status, approved_by_operator_id, approved_at, expires_at, revoked_by_operator_id,
    revoked_at, revoke_reason, consumed_registration_id, consumed_at)
    ON public.office_onsite_designation TO sairo_operator_runtime;
GRANT SELECT, INSERT ON public.office_registration_onsite_check TO sairo_operator_runtime;
GRANT SELECT, INSERT ON public.office_registration_onsite_approval TO sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.office_onsite_designation_id_seq,
    public.office_registration_onsite_check_id_seq,
    public.office_registration_onsite_approval_id_seq TO sairo_operator_runtime;

COMMIT;
