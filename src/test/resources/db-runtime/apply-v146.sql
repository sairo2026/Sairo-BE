BEGIN;
REVOKE ALL ON TABLE public.record_change_event
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.record_change_event_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;

GRANT SELECT, INSERT ON TABLE public.record_change_event TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.record_change_event_id_seq TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.record_change_event TO sairo_operator_runtime;
COMMIT;
