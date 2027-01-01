BEGIN;
REVOKE ALL ON FUNCTION public.sairo_stored_file_in_use(text) FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT EXECUTE ON FUNCTION public.sairo_stored_file_in_use(text) TO sairo_member_runtime, sairo_operator_runtime;
COMMIT;
