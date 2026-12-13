-- 운영 원문을 공개한 뒤 적용한다. 카탈로그의 효력은 DB에 실제 반영한 시각부터 적용한다.
INSERT INTO terms_catalog (terms_code, terms_version, title, category, required, document_url,
    content_hash, effective_at, display_context, reconsent_required, change_summary)
VALUES ('PRIVACY', '1.1.3', '사이로 개인정보처리방침', 'NOTICE', false, '/legal/privacy',
    '0e75af4837dbf136e82c1ed4ca1b0d0da308f972097efe3200823835bd8c9b5d',
    CURRENT_TIMESTAMP, 'SIGNUP', false,
    '서비스 화면과 API 요청의 실제 경유 경로 및 로그 처리 범위를 설명합니다. 이전 방침은 https://app.sairo.agency/legal/privacy?version=1.1.2 에서 확인할 수 있습니다.')
ON CONFLICT (terms_code, terms_version) DO NOTHING;
