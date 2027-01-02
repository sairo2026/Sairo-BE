BEGIN;
REVOKE ALL ON TABLE
    public.export_audit_event
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE
    public.export_audit_event_id_seq
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.export_audit_event TO sairo_member_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.export_audit_event TO sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.export_audit_event_id_seq TO sairo_member_runtime, sairo_operator_runtime;
COMMIT;
