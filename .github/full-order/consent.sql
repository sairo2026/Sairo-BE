\set ON_ERROR_STOP on
BEGIN;
INSERT INTO policy_document (doc_type, version, status, body, change_summary, requires_consent,
    effective_at, published_at, created_by_operator_id, reviewed_by_operator_id, published_by_operator_id)
SELECT doc_type, '1.0', 'PUBLISHED', doc_type || ' 합성 본문', '합성', true, now() - interval '30 days', now() - interval '30 days', 901, 902, 901
FROM (VALUES ('PROCESSING_OUTSOURCING'), ('SUBPROCESSORS')) AS d(doc_type);
COMMIT;
