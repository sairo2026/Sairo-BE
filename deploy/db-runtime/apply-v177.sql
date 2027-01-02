BEGIN;
REVOKE ALL ON SEQUENCE public.import_upload_id_seq FROM sairo_operator_runtime;
GRANT INSERT ON TABLE public.import_upload, public.import_upload_part TO sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.import_upload_id_seq TO sairo_operator_runtime;
COMMIT;
