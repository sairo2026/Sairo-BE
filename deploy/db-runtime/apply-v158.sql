BEGIN;
REVOKE ALL ON TABLE public.office_membership_invitation FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.office_membership_invitation_id_seq FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.office_membership_invitation TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.office_membership_invitation_id_seq TO sairo_member_runtime;
GRANT SELECT, UPDATE, DELETE ON TABLE public.office_membership_invitation TO sairo_operator_runtime;
COMMIT;
