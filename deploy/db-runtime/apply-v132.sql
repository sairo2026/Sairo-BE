BEGIN;
REVOKE ALL ON TABLE public.import_permission_event FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.import_permission_event_id_seq FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON public.import_permission_event TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.import_permission_event_id_seq TO sairo_member_runtime;
COMMIT;
