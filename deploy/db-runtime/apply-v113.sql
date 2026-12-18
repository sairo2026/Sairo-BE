BEGIN;
REVOKE ALL ON TABLE public.property_active_count
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT ON TABLE public.property_active_count TO sairo_member_runtime;
COMMIT;
