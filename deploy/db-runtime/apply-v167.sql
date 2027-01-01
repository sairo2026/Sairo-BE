BEGIN;
REVOKE ALL ON TABLE public.demand_match_exclusion FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.demand_match_exclusion_id_seq FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE (restored_at, restored_by_membership_id) ON TABLE public.demand_match_exclusion TO sairo_member_runtime;
COMMIT;
