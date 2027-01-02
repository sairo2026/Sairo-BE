-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V157 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.app_user IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.app_user
               WHERE email_linked_at IS NOT NULL OR kakao_linked_at IS NOT NULL
                  OR signup_privacy_version IS NOT NULL) THEN
        RAISE EXCEPTION 'V157 login link times or signup records exist, preserve the schema';
    END IF;
END $$;

DROP TRIGGER clear_stale_login_link_time ON public.app_user;
DROP FUNCTION public.sairo_clear_stale_login_link_time();
ALTER TABLE public.app_user
    DROP COLUMN email_linked_at,
    DROP COLUMN kakao_linked_at,
    DROP COLUMN signup_privacy_version;
COMMIT;
