REVOKE ALL ON TABLE
    public.bulk_job, public.bulk_job_item, public.export_audit_event, public.export_schedule,
    public.import_session, public.import_upload, public.import_upload_part
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE
    public.bulk_job_id_seq, public.export_audit_event_id_seq,
    public.import_session_id_seq, public.import_upload_id_seq
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;

GRANT SELECT, INSERT, UPDATE ON TABLE
    public.bulk_job, public.bulk_job_item, public.import_session, public.import_upload
TO sairo_member_runtime;
GRANT SELECT, INSERT ON TABLE public.export_audit_event TO sairo_member_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.import_upload_part TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE
    public.bulk_job_id_seq, public.export_audit_event_id_seq,
    public.import_session_id_seq, public.import_upload_id_seq
TO sairo_member_runtime;

GRANT SELECT, DELETE ON TABLE
    public.bulk_job, public.bulk_job_item, public.import_session,
    public.import_upload, public.import_upload_part
TO sairo_operator_runtime;
GRANT UPDATE (updated_at) ON TABLE public.bulk_job TO sairo_operator_runtime;
GRANT UPDATE (status, failure_code, updated_at) ON TABLE public.import_upload TO sairo_operator_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.export_audit_event TO sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.export_audit_event_id_seq TO sairo_operator_runtime;

GRANT SELECT, INSERT, UPDATE ON TABLE public.export_schedule TO sairo_member_runtime;
GRANT SELECT, UPDATE, DELETE ON TABLE public.export_schedule TO sairo_operator_runtime;
