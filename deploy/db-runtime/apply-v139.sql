BEGIN;
REVOKE ALL ON TABLE
    public.bulk_job,
    public.bulk_job_item
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE
    public.bulk_job_id_seq
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.bulk_job TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.bulk_job TO sairo_operator_runtime;
GRANT UPDATE (updated_at) ON TABLE public.bulk_job TO sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.bulk_job_item TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.bulk_job_item TO sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.bulk_job_id_seq TO sairo_member_runtime;
COMMIT;
