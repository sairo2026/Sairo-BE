INSERT INTO terms_catalog (terms_code, terms_version, title, category, required, document_url,
    content_hash, effective_at, display_context, reconsent_required)
VALUES ('REFUND_POLICY', '1.1', '사이로 환불정책', 'NOTICE', false, '/legal/refund-policy',
    '76a55240d3c5d86a86793b43d3c8a99e6b464ddbe0cfa4592cd0a514412a83f3',
    TIMESTAMPTZ '2026-11-23 00:00:00+09', 'PURCHASE', false)
ON CONFLICT (terms_code, terms_version) DO NOTHING;
