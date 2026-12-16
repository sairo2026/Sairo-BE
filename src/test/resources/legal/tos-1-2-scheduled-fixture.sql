INSERT INTO terms_catalog (terms_code, terms_version, title, category, required, document_url,
    content_hash, effective_at, display_context, reconsent_required, change_summary)
VALUES ('TOS', '1.2', '사이로 이용약관', 'TERMS', true, '/legal/terms',
    '1294ce55ce1d7573033db3637e05bf7dddaae58c09db3b23d1d4ef13a61f02b7',
    TIMESTAMPTZ '2026-12-15 19:00:00+09', 'SIGNUP', false,
    '회사의 개인정보 처리 위탁에 관한 책임과 별도 재위탁 동의 절차를 명확히 했습니다. 시행 시각은 2026년 12월 15일 19:00(KST)입니다. 기존 이용약관 동의는 유효하며 시행 전에 해지를 예약하거나 탈퇴할 수 있습니다. 이전 약관은 https://app.sairo.agency/legal/terms?version=1.1 에서, 예정 약관은 https://app.sairo.agency/legal/terms?version=1.2 에서 확인할 수 있습니다.')
ON CONFLICT (terms_code, terms_version) DO NOTHING;
