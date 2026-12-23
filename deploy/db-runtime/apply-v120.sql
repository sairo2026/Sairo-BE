BEGIN;
REVOKE ALL ON TABLE public.stored_file_retention, public.stored_file_retention_event,
    public.stored_file_retention_scope
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.stored_file_retention TO sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.stored_file_retention_event TO sairo_operator_runtime;
GRANT SELECT ON TABLE public.stored_file_retention_scope TO sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.stored_file_retention_id_seq, public.stored_file_retention_event_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.stored_file_retention_id_seq, public.stored_file_retention_event_id_seq
    TO sairo_operator_runtime;
COMMIT;
