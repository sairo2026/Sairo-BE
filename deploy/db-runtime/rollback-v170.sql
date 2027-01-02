-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V170 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.push_delivery, public.app_user_push_preference, public.notification_feed_state,
    public.notification_event,
    public.mobile_device IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.push_delivery)
       OR EXISTS (SELECT FROM public.app_user_push_preference)
       OR EXISTS (SELECT FROM public.mobile_device WHERE token_kind <> 'FCM_TOKEN' OR session_hash IS NOT NULL) THEN
        RAISE EXCEPTION 'V170 push records exist, preserve the schema';
    END IF;
END $$;
DROP TABLE public.push_delivery, public.app_user_push_preference, public.notification_feed_state,
    public.notification_event;
DROP INDEX public.ix_mobile_device_session;
ALTER TABLE public.mobile_device
    DROP CONSTRAINT mobile_device_token_kind_check,
    DROP COLUMN token_kind,
    DROP COLUMN session_hash;
COMMIT;
