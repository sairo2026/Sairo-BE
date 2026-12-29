SET LOCAL lock_timeout = '3s';

UPDATE public.terms_catalog
   SET effective_at = TIMESTAMPTZ '2026-12-13 00:00:00+09'
 WHERE terms_code = 'PRIVACY' AND terms_version = '1.1.3'
   AND effective_at >= TIMESTAMPTZ '2026-12-22 00:00:00+09';

INSERT INTO public.terms_catalog (terms_code, terms_version, title, category, required, document_url,
    content_hash, effective_at, display_context, reconsent_required, change_summary)
VALUES ('PRIVACY', '1.2.1', '사이로 개인정보처리방침', 'NOTICE', false, '/legal/privacy',
    '65825cb1441c3d7ace8b24316f40956ef187696da14b5f2196d2ae1b71e4ba6b',
    TIMESTAMPTZ '2026-12-22 00:00:00+09', 'SIGNUP', false,
    '처리 근거를 정보주체와 처리의 종류에 따라 나누고, 수탁사 표(법인명, 이메일 발송, 위탁 기간)와 국외 이전 기재(근거와 5가지 사항, 확인 중인 사실, Resend 잔존 기록)를 보완했으며, 링크 화면의 입력 범위, 선택 기능, 동의 철회, 보관 기간과 처리방침 변경 절차를 실제 구현에 맞춰 고쳤습니다. 시행 전에 이루어진 처리는 이 개정으로 소급해 달라지지 않습니다.')
ON CONFLICT (terms_code, terms_version) DO NOTHING;
