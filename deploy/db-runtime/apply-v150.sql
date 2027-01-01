BEGIN;
REVOKE ALL ON TABLE public.contract_notice_timing FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.contract_notice_timing TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.contract_notice_timing TO sairo_operator_runtime;
COMMIT;
