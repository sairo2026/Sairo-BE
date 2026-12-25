-- 비회원 링크 입력 전 필수 동의 문구 두 항목을 카탈로그에 등록한다. 데이터만 넣고 표·열·제약은 바꾸지 않는다.
-- content_hash는 GuestLinkConsentCatalog의 sourceText(변수를 채우기 전 원문) SHA-256이며 코드의 문구와 이 값은 시험이 맞춘다.
INSERT INTO terms_catalog (terms_code, terms_version, title, category, required, document_url,
    content_hash, effective_at, display_context, reconsent_required, change_summary)
VALUES
    ('GUEST_LINK_NOTICE_APPROVER', '1.1', '승인자 링크 개인정보 안내', 'NOTICE', false,
     '/legal/link-notice/approver',
     '10fd213a95e4d61999e791d20f5b1569dfd145ac7f5bbb36bacd2ce3d047d7b5',
     CURRENT_TIMESTAMP, 'LINK_NOTICE', false,
     '보관 문구를 삭제 또는 익명화 기준으로 정리하고 문의 안내를 링크를 보낸 사무소로 바꿉니다.'),
    ('GUEST_LINK_NOTICE_CUSTOMER', '1.1', '고객 링크 개인정보 안내', 'NOTICE', false,
     '/legal/link-notice/customer',
     '1e3f9990f0299cc67d14c4b5e9c3acdc948267caee1eec8ec2655433af01b850',
     CURRENT_TIMESTAMP, 'LINK_NOTICE', false,
     '보관 기준을 링크 사용 기한 종료 또는 폐기일로 정리합니다.'),
    ('GUEST_LINK_CONSENT_CUSTOMER', '1.0', '고객 링크 개인정보 수집·이용 동의', 'NOTICE', false,
     '/legal/link-consent/customer',
     'edcee8229218fa31a5ec467e25221fcc3788e0273d04d5d0b30cb0a30336d734',
     CURRENT_TIMESTAMP, 'LINK_NOTICE', false,
     '고객 링크에서 방문 가능 시간을 입력하기 전에 개인정보 수집·이용 동의를 필수로 받습니다.'),
    ('GUEST_LINK_CONSENT_APPROVER', '1.0', '승인자 링크 개인정보 수집·이용 동의', 'NOTICE', false,
     '/legal/link-consent/approver',
     '70aa3fecc09f3284aecdc51d9a13843d91624a092449f72158b44044ea782f74',
     CURRENT_TIMESTAMP, 'LINK_NOTICE', false,
     '승인자 링크에서 방문 조건 저장과 방문 신청 응답, 방문 평가를 하기 전에 개인정보 수집·이용 동의를 필수로 받습니다.')
ON CONFLICT (terms_code, terms_version) DO NOTHING;
