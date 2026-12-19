CREATE FUNCTION public.sairo_purge_application_mail_feedback() RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    cutoff timestamptz := clock_timestamp();
    batch_size constant integer := 500;
    feedback_count integer;
    suppression_count integer;
BEGIN
    WITH due AS (
        SELECT id FROM public.application_mail_feedback
        WHERE created_at < cutoff - interval '2160 hours'
        ORDER BY created_at, id LIMIT batch_size FOR UPDATE SKIP LOCKED
    )
    DELETE FROM public.application_mail_feedback feedback USING due WHERE feedback.id = due.id;
    GET DIAGNOSTICS feedback_count = ROW_COUNT;

    WITH due AS (
        SELECT recipient_hash FROM public.application_mail_suppression
        WHERE expires_at <= cutoff ORDER BY expires_at, recipient_hash
        LIMIT batch_size FOR UPDATE SKIP LOCKED
    )
    DELETE FROM public.application_mail_suppression suppression USING due
    WHERE suppression.recipient_hash = due.recipient_hash;
    GET DIAGNOSTICS suppression_count = ROW_COUNT;

    RETURN feedback_count = batch_size OR suppression_count = batch_size;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_purge_application_mail_feedback() FROM PUBLIC;
