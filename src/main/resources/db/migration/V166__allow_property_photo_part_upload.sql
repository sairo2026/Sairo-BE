SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

DO $$
DECLARE
    relations text[] := ARRAY['import_upload', 'deletion_pending_object'];
    modes text[] := ARRAY['ACCESS EXCLUSIVE', 'ACCESS EXCLUSIVE'];
    lead_no integer := 1;
    try_no integer;
    deadline timestamptz := clock_timestamp() + interval '20 seconds';
BEGIN
    LOOP
        BEGIN
            try_no := lead_no;
            EXECUTE format('LOCK TABLE public.%I IN %s MODE', relations[lead_no], modes[lead_no]);
            FOR i IN 1..array_length(relations, 1) LOOP
                CONTINUE WHEN i = lead_no;
                try_no := i;
                EXECUTE format('LOCK TABLE public.%I IN %s MODE NOWAIT', relations[i], modes[i]);
            END LOOP;
            EXIT;
        EXCEPTION WHEN lock_not_available THEN
            IF clock_timestamp() > deadline THEN
                RAISE;
            END IF;
            lead_no := try_no;
            PERFORM pg_sleep(0.1);
        END;
    END LOOP;
END;
$$;

ALTER TABLE public.import_upload
    DROP CONSTRAINT import_upload_kind_check,
    ADD CONSTRAINT import_upload_kind_check CHECK (
        kind IN ('IMPORT', 'CONTRACT_DOCUMENT', 'REGISTRATION_EVIDENCE', 'PROPERTY_PHOTO'));

ALTER TABLE public.deletion_pending_object
    ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN attempt_count integer NOT NULL DEFAULT 0;

COMMENT ON COLUMN public.deletion_pending_object.next_attempt_at IS '파일 삭제를 다시 시도할 수 있는 시각';
COMMENT ON COLUMN public.deletion_pending_object.attempt_count IS '파일 삭제를 시작한 횟수. 0이면 아직 시작하지 않아 등록할 수 있고, 10이면 자동으로 다시 하지 않고 사람이 확인한다';

CREATE FUNCTION public.sairo_stored_file_in_use(p_key text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
    SELECT EXISTS (SELECT FROM public.property_photo WHERE object_key = p_key)
        OR EXISTS (SELECT FROM public.legal_provider_contract_copy
                    WHERE storage_key = p_key
                       OR (substring(p_key FROM '[^/]*$') ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}'
                           AND strpos(lower(storage_key), lower(substring(p_key FROM '[^/]*$'))) > 0))
        OR EXISTS (SELECT FROM public.contract_document WHERE object_key = p_key)
        OR EXISTS (SELECT FROM public.office_registration_evidence WHERE object_key = p_key)
        OR EXISTS (SELECT FROM public.support_inquiry_attachment WHERE object_key = p_key)
        OR EXISTS (SELECT FROM public.import_batch WHERE file_object_key = p_key)
        OR EXISTS (SELECT FROM public.import_upload_part WHERE object_key = p_key)
        OR EXISTS (SELECT FROM public.export_job WHERE file_object_key = p_key)
        OR EXISTS (SELECT FROM public.ops_raw_access_grant WHERE file_object_key = p_key);
$$;

REVOKE ALL ON FUNCTION public.sairo_stored_file_in_use(text) FROM PUBLIC;

DO $$
DECLARE
    deferred boolean := current_setting('sairo.defer_customer_phone_pair_backfill', true)
                        IS NOT DISTINCT FROM 'on';
    existing oid := to_regclass('public.ix_property_photo_object_key');
BEGIN
    IF existing IS NULL THEN
        IF NOT deferred THEN
            CREATE INDEX ix_property_photo_object_key ON public.property_photo (object_key);
            COMMENT ON INDEX public.ix_property_photo_object_key IS '지운 사진의 파일을 다른 사진이 쓰는지 표를 모두 읽지 않고 찾는 색인이다';
        END IF;
    ELSIF NOT EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indexrelid = existing AND i.indrelid = 'public.property_photo'::regclass
          AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_property_photo_object_key ON public.property_photo USING btree (object_key)'
          AND i.indislive AND ((i.indisvalid AND i.indisready) OR deferred)
    ) THEN
        RAISE EXCEPTION 'V166 ix_property_photo_object_key is invalid or has an unexpected definition';
    END IF;
END $$;
