-- 비회원 링크 입력 전 필수 동의 문구 두 항목을 카탈로그에 등록한다. 데이터만 넣고 표·열·제약은 바꾸지 않는다.
-- content_hash는 GuestLinkConsentCatalog의 sourceText(변수를 채우기 전 원문) SHA-256이며 코드의 문구와 이 값은 시험이 맞춘다.
INSERT INTO terms_catalog (terms_code, terms_version, title, category, required, document_url,
    content_hash, effective_at, display_context, reconsent_required, change_summary)
VALUES
    ('GUEST_LINK_CONSENT_CUSTOMER', '1.0', '고객 링크 개인정보 수집·이용 동의', 'NOTICE', false,
     '/legal/link-consent/customer',
     'd1bbfb95c13da1cad755d2efe2dd253ea9de57dd7ce1b749a566bd38cfb0a685',
     CURRENT_TIMESTAMP, 'LINK_NOTICE', false,
     '고객 링크에서 방문 가능 시간을 입력하기 전에 개인정보 수집·이용 동의를 필수로 받습니다.'),
    ('GUEST_LINK_CONSENT_APPROVER', '1.0', '승인자 링크 개인정보 수집·이용 동의', 'NOTICE', false,
     '/legal/link-consent/approver',
     '45e69ec392c856e1e2f450c351500f7cdc77f0fc74b8420105918090c1b865c7',
     CURRENT_TIMESTAMP, 'LINK_NOTICE', false,
     '승인자 링크에서 방문 조건 저장과 방문 신청 응답, 방문 평가를 하기 전에 개인정보 수집·이용 동의를 필수로 받습니다.')
ON CONFLICT (terms_code, terms_version) DO NOTHING;
