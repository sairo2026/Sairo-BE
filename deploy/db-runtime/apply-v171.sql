BEGIN;
REVOKE ALL ON TABLE public.property_activation, public.property_activation_file
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.property_activation_id_seq
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.property_activation TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.property_activation_file TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.property_activation_id_seq TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.property_activation TO sairo_operator_runtime;
GRANT UPDATE (updated_at) ON TABLE public.property_activation TO sairo_operator_runtime;
COMMIT;
