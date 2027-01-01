BEGIN;

WITH operator AS (
    INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled, totp_secret_encrypted)
    VALUES ('perf-consent-operator', '성능시험 운영자', 'ACTIVE', true, 'x')
    RETURNING id
)
INSERT INTO policy_document (doc_type, version, status, body, change_summary, requires_consent,
    effective_at, published_at, created_by_operator_id, reviewed_by_operator_id, published_by_operator_id)
SELECT d.doc_type, '1.0', 'PUBLISHED', d.doc_type || ' 성능시험 본문', '성능시험', true,
    now() - interval '1 day', now() - interval '1 day', o.id, o.id, o.id
FROM operator o CROSS JOIN (VALUES ('PROCESSING_OUTSOURCING'), ('SUBPROCESSORS')) AS d(doc_type);

INSERT INTO office_subprocessing_consent_event (office_id, purpose_code, requirement_type, event_type,
    notice_version, provider_list_version, notice_sha256, provider_list_sha256, copy_version, copy_sha256,
    recorded_by_user_id, recorded_by_membership_id, recorded_role, recorded_at)
SELECT s.office_id, 'SERVICE_INFRA', 'REQUIRED', 'CONSENT', '1.0', '1.0',
    encode(sha256(convert_to('PROCESSING_OUTSOURCING 성능시험 본문', 'UTF8')), 'hex'),
    encode(sha256(convert_to('SUBPROCESSORS 성능시험 본문', 'UTF8')), 'hex'),
    'SUBPROC-COPY-C3',
    encode(sha256(convert_to(
        'SUBPROC-COPY-C3|SERVICE_INFRA|처리위탁 안내와 수탁사 목록에 적힌 서비스 운영 재위탁'
        '(서버, 데이터베이스, 파일 저장, 모니터링, 화면 제공, 전송 보호)에 동의합니다. (필수)', 'UTF8')), 'hex'),
    m.user_id, m.id, 'OWNER', now() - interval '1 hour'
FROM perf_seed_office s
JOIN office_membership m ON m.id = s.first_member_id AND m.role = 'OWNER';

DO $$
BEGIN
    IF EXISTS (SELECT FROM perf_seed_office s WHERE NOT EXISTS (
        SELECT FROM office_subprocessing_consent_event e WHERE e.office_id = s.office_id)) THEN
        RAISE EXCEPTION 'Every performance office needs a consent event';
    END IF;
END
$$;

COMMIT;
ANALYZE policy_document;
ANALYZE office_subprocessing_consent_event;
