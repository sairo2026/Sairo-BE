-- 개인정보처리방침 정정본 1.1.1을 카탈로그에 더한다. 1.1 행은 이미 시행 중이라 그대로 두고, 현재 버전은 시행 시각으로 정해진다.
-- content_hash는 프런트엔드 본문 상수(PRIVACY_BODY)를 개행 LF, UTF-8로 인코딩한 SHA-256이다.
-- NOTICE 분류라 재동의는 요구하지 않는다.
INSERT INTO terms_catalog (terms_code, terms_version, title, category, required, document_url, content_hash, effective_at, display_context, reconsent_required, change_summary)
VALUES
    ('PRIVACY', '1.1.1', '사이로 개인정보처리방침', 'NOTICE', false, '/legal/privacy', '3422afb570e7775a61ef15977d444163e5c8ced1da773519f5e292dc4063c162', TIMESTAMPTZ '2026-12-12 00:00:00+09', 'SIGNUP', false, '개인정보처리방침 1.1.1은 정정본입니다. 처리 위탁(이메일 발송 공급자 등)과 국외 이전 기재를 실제 처리에 맞게 바로잡았습니다.')
ON CONFLICT (terms_code, terms_version) DO NOTHING;
