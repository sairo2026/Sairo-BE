BEGIN;
REVOKE ALL ON TABLE
    public.import_session,
    public.import_upload,
    public.import_upload_part
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE
    public.import_session_id_seq,
    public.import_upload_id_seq
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.import_session TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.import_session TO sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.import_upload TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.import_upload TO sairo_operator_runtime;
GRANT UPDATE (status, failure_code, updated_at) ON TABLE public.import_upload TO sairo_operator_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.import_upload_part TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.import_upload_part TO sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.import_session_id_seq TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.import_upload_id_seq TO sairo_member_runtime;
COMMIT;
