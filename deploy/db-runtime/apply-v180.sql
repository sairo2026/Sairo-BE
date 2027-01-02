BEGIN;
REVOKE ALL ON FUNCTION
    public.sairo_start_operator_attachment_upload(bigint, bigint, text, bigint, text, integer, integer, timestamptz),
    public.sairo_add_operator_attachment_part(bigint, integer, text, text, timestamptz)
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT EXECUTE ON FUNCTION
    public.sairo_start_operator_attachment_upload(bigint, bigint, text, bigint, text, integer, integer, timestamptz),
    public.sairo_add_operator_attachment_part(bigint, integer, text, text, timestamptz)
TO sairo_operator_runtime;
COMMIT;
