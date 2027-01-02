SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

DO $$
DECLARE
    deadline timestamptz := clock_timestamp() + interval '20 seconds';
BEGIN
    LOOP
        BEGIN
            LOCK TABLE public.import_upload IN ACCESS EXCLUSIVE MODE;
            EXIT;
        EXCEPTION WHEN lock_not_available THEN
            IF clock_timestamp() > deadline THEN
                RAISE;
            END IF;
            PERFORM pg_sleep(0.1);
        END;
    END LOOP;
END;
$$;

ALTER TABLE public.import_upload
    DROP CONSTRAINT import_upload_kind_check,
    ADD CONSTRAINT import_upload_kind_check CHECK (
        kind IN ('IMPORT', 'CONTRACT_DOCUMENT', 'REGISTRATION_EVIDENCE', 'PROPERTY_PHOTO',
                 'SUPPORT_ATTACHMENT', 'OPERATOR_SUPPORT_ATTACHMENT'));

CREATE FUNCTION public.sairo_start_operator_attachment_upload(
    p_inquiry_id bigint, p_operator_id bigint, p_file_name text, p_file_size bigint, p_file_sha256 text,
    p_part_bytes integer, p_part_count integer, p_now timestamptz) RETURNS bigint
LANGUAGE sql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
    INSERT INTO public.import_upload (kind, subject_id, user_id, file_name, file_size, file_sha256,
        part_bytes, part_count, created_at, updated_at)
    VALUES ('OPERATOR_SUPPORT_ATTACHMENT', p_inquiry_id, p_operator_id, p_file_name, p_file_size,
        p_file_sha256, p_part_bytes, p_part_count, p_now, p_now)
    RETURNING id;
$$;

CREATE FUNCTION public.sairo_add_operator_attachment_part(
    p_upload_id bigint, p_part_no integer, p_object_key text, p_part_sha256 text, p_now timestamptz) RETURNS integer
LANGUAGE sql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
    INSERT INTO public.import_upload_part (upload_id, part_no, object_key, part_sha256, created_at)
    SELECT u.id, p_part_no, p_object_key, p_part_sha256, p_now
    FROM public.import_upload u
    WHERE u.id = p_upload_id AND u.kind = 'OPERATOR_SUPPORT_ATTACHMENT' AND u.status = 'UPLOADING'
      AND p_part_no < u.part_count
      AND starts_with(p_object_key, format('import-batches/%s/uploads/%s/', u.subject_id, u.id))
    RETURNING part_no;
$$;

REVOKE ALL ON FUNCTION public.sairo_start_operator_attachment_upload(bigint, bigint, text, bigint, text, integer, integer, timestamptz) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_add_operator_attachment_part(bigint, integer, text, text, timestamptz) FROM PUBLIC;
