SET LOCAL lock_timeout = '3s';

ALTER TABLE public.app_user
    ADD COLUMN email_linked_at timestamptz,
    ADD COLUMN kakao_linked_at timestamptz;

COMMENT ON COLUMN public.app_user.email_linked_at IS '이메일 로그인을 연결한 시각이다. 이 열이 생기기 전에 연결한 계정은 시각을 알 수 없어 비어 있다';

COMMENT ON COLUMN public.app_user.kakao_linked_at IS '카카오 로그인을 연결한 시각이다. 이 열이 생기기 전에 연결한 계정은 시각을 알 수 없어 비어 있다';
