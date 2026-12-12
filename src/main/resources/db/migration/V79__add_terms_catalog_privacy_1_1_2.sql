-- 개인정보처리방침 정정본 1.1.2를 카탈로그에 더한다. 1.1.1 행은 그대로 두고, 현재 버전은 시행 시각으로 정해진다.
-- 시행 시각은 1.1.1(2026-12-12 00:00+09)과 같으면 현재 버전 조회가 두 행을 돌려주므로 1분 뒤로 둔다.
-- content_hash는 프런트엔드 본문 상수(PRIVACY_BODY)를 개행 LF, UTF-8로 인코딩한 SHA-256이다.
-- NOTICE 분류라 재동의는 요구하지 않는다.
INSERT INTO terms_catalog (terms_code, terms_version, title, category, required, document_url, content_hash, effective_at, display_context, reconsent_required, change_summary)
VALUES
    ('PRIVACY', '1.1.2', '사이로 개인정보처리방침', 'NOTICE', false, '/legal/privacy', 'd487034ab5325a256672c7f1f54c47eae20c3b59f47f904e25d1940bc283535b', TIMESTAMPTZ '2026-12-12 00:01:00+09', 'SIGNUP', false, '개인정보처리방침 1.1.2는 정정본입니다. 이메일 발송 업체를 서울 리전의 서비스로 바꾼 사실에 맞춰 바로잡았습니다. 이미 이루어진 처리는 이 정정으로 소급해 달라지지 않습니다.')
ON CONFLICT (terms_code, terms_version) DO NOTHING;
