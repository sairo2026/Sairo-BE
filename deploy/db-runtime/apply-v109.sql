BEGIN;
REVOKE ALL ON TABLE public.property_exact_search_row
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT ON TABLE public.property_exact_search_row TO sairo_member_runtime;
COMMIT;
