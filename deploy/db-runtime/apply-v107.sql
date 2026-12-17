BEGIN;
REVOKE ALL ON TABLE public.visit_coordination_status_count
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT ON TABLE public.visit_coordination_status_count TO sairo_member_runtime;
COMMIT;
