BEGIN;
REVOKE ALL ON TABLE public.demand_match_exclusion FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.demand_match_exclusion_id_seq FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.demand_match_exclusion TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.demand_match_exclusion_id_seq TO sairo_member_runtime;
COMMIT;
