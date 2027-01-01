SET LOCAL lock_timeout = '3s';

ALTER TABLE public.app_user
    ADD COLUMN email_linked_at timestamptz,
    ADD COLUMN kakao_linked_at timestamptz,
    ADD COLUMN signup_privacy_version varchar(20);

COMMENT ON COLUMN public.app_user.signup_privacy_version IS '가입이 저장된 시점에 게시 중인 개인정보처리방침 버전이다. 가입자가 화면에서 본 버전이라는 뜻이 아니며 동의 기록도 아니다. 이 열이 생기기 전에 가입한 계정은 비어 있다';

COMMENT ON COLUMN public.app_user.email_linked_at IS '이메일 로그인을 연결한 시각이다. 이 열이 생기기 전에 연결한 계정은 시각을 알 수 없어 비어 있다';

COMMENT ON COLUMN public.app_user.kakao_linked_at IS '카카오 로그인을 연결한 시각이다. 이 열이 생기기 전에 연결한 계정은 시각을 알 수 없어 비어 있다';

CREATE FUNCTION public.sairo_clear_stale_login_link_time() RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NEW.email_linked_at IS NOT DISTINCT FROM OLD.email_linked_at
        AND (NEW.email IS NOT NULL AND NEW.password_hash IS NOT NULL)
            <> (OLD.email IS NOT NULL AND OLD.password_hash IS NOT NULL) THEN
        NEW.email_linked_at := NULL;
    END IF;
    IF NEW.kakao_linked_at IS NOT DISTINCT FROM OLD.kakao_linked_at
        AND (NEW.kakao_provider_key IS DISTINCT FROM OLD.kakao_provider_key
            OR (NEW.kakao_unlinked_at IS NULL) <> (OLD.kakao_unlinked_at IS NULL)) THEN
        NEW.kakao_linked_at := NULL;
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_clear_stale_login_link_time() FROM PUBLIC;

CREATE TRIGGER clear_stale_login_link_time
BEFORE UPDATE OF email, password_hash, kakao_provider_key, kakao_unlinked_at ON public.app_user
FOR EACH ROW
WHEN (OLD.email_linked_at IS NOT NULL OR OLD.kakao_linked_at IS NOT NULL)
EXECUTE FUNCTION public.sairo_clear_stale_login_link_time();

COMMENT ON FUNCTION public.sairo_clear_stale_login_link_time() IS '연결 시각을 모르는 예전 서버가 연결을 풀거나 다시 맺으면 지난 연결 시각을 비운다. 새 서버가 시각을 함께 바꾸면 건드리지 않는다';
