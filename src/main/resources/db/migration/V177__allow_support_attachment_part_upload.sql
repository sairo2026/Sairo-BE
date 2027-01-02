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
