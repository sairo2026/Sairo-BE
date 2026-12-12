REVOKE ALL ON TABLE public.guest_privacy_followup FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.guest_privacy_followup TO sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON TABLE public.guest_privacy_notice_confirmation FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.guest_privacy_notice_confirmation TO sairo_operator_runtime;
