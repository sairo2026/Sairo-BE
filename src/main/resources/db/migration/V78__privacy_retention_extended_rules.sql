-- 도입 문의, 고객 기본 방문 선호, 선택 동의 증거의 보관 규칙 후보. 모든 값은 DOCS 확정 전 가정(ASSUMPTION)이며
-- 실제 삭제는 플래그를 켜고 운영자가 파기 큐에서 실행할 때만 일어난다.
DO $$
DECLARE
    constraint_row record;
    dropped integer := 0;
BEGIN
    FOR constraint_row IN
        SELECT conname FROM pg_constraint
         WHERE conrelid = 'public.legal_retention_rule'::regclass AND contype = 'c'
           AND position('anchor_event' IN pg_get_constraintdef(oid)) > 0
    LOOP
        EXECUTE format('ALTER TABLE public.legal_retention_rule DROP CONSTRAINT %I', constraint_row.conname);
        dropped := dropped + 1;
    END LOOP;
    IF dropped <> 1 THEN
        RAISE EXCEPTION 'expected one anchor_event check, found %', dropped;
    END IF;
END;
$$;

ALTER TABLE legal_retention_rule
    ADD CONSTRAINT ck_legal_retention_rule_anchor_event
        CHECK (anchor_event IN ('WITHDRAWN_AT','RECORDED_AT','APPROVAL_END','ACCESSED_AT','COMPLETED_AT','CLOSED_AT','CONTRACT_END','ISSUED_AT','LAST_RESPONSE_AT','LAST_USED_AT'));

INSERT INTO legal_retention_rule (rule_code, data_group_label, retention_days, anchor_event, basis_note, status)
VALUES
    ('ENTERPRISE_LEAD_CLOSED', '도입 문의와 견적·상태 이력(종료 후)', 5, 'CLOSED_AT', '내부 기준(DOCS 내부 검토 2026-12-12). 문의가 종료되면 5일 안에 파기한다. 계약 체결·수락 견적·청구서에 연결된 견적이 있는 문의는 지우지 않는다', 'ASSUMPTION'),
    ('ENTERPRISE_LEAD', '도입 문의와 견적·상태 이력(진행 중)', 365, 'LAST_RESPONSE_AT', '내부 기준(DOCS 내부 검토 2026-12-12). 종료되지 않은 문의는 마지막 응대(상태 변경 이력, 메모·열람·알림 제외) 뒤 1년을 넘기지 않는다', 'ASSUMPTION'),
    ('CUSTOMER_VISIT_PREFERENCE_IDLE', '고객 기본 방문 선호(마지막 저장 후)', 365, 'LAST_USED_AT', '내부 기준(DOCS 내부 검토 2026-12-12). 마지막으로 저장·갱신한 날부터 1년. 철회된 선호는 기간과 관계없이 지운다. 사용 시각을 따로 남기지 않아 저장·갱신일을 기준으로 한다', 'ASSUMPTION'),
    ('GUEST_CONSENT_EVIDENCE', '비회원 선택 동의 증거(철회·사무소 종료 후)', 1095, 'WITHDRAWN_AT', '내부 기준(DOCS 내부 검토 2026-12-12). 유효한 동의의 증거는 보관한다. 마지막 기록이 철회이면 철회 뒤, 사무소가 종료되면 종료 뒤 3년이 지나 지운다', 'ASSUMPTION'),
    ('OFFICE_SUBPROCESSING_CONSENT_EVENT', '사무소 재위탁 동의 증거(철회·사무소 종료 후)', 1095, 'WITHDRAWN_AT', '내부 기준(DOCS 내부 검토 2026-12-12). 유효한 동의의 증거는 보관한다. 마지막 기록이 철회이면 철회 뒤, 사무소가 종료되면 종료 뒤 3년이 지나 지운다', 'ASSUMPTION')
ON CONFLICT (rule_code) DO NOTHING;

ALTER TABLE enterprise_lead
    ADD COLUMN privacy_notice_code VARCHAR(40),
    ADD COLUMN privacy_notice_version VARCHAR(20),
    ADD COLUMN privacy_notice_sha256 CHAR(64),
    ADD COLUMN privacy_notice_acknowledged_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_enterprise_lead_privacy_notice CHECK (
        (privacy_notice_code IS NULL AND privacy_notice_version IS NULL
            AND privacy_notice_sha256 IS NULL AND privacy_notice_acknowledged_at IS NULL)
        OR (privacy_notice_code IS NOT NULL AND privacy_notice_version IS NOT NULL
            AND privacy_notice_sha256 IS NOT NULL AND privacy_notice_acknowledged_at IS NOT NULL));

COMMENT ON COLUMN enterprise_lead.privacy_notice_code IS '접수 때 확인한 개인정보 안내 키. 이 기능 도입 전 문의는 비어 있다';
COMMENT ON COLUMN enterprise_lead.privacy_notice_version IS '접수 때 확인한 개인정보 안내 버전';
COMMENT ON COLUMN enterprise_lead.privacy_notice_sha256 IS '접수 때 확인한 개인정보 안내 본문의 SHA-256';
COMMENT ON COLUMN enterprise_lead.privacy_notice_acknowledged_at IS '개인정보 안내를 확인하고 접수한 시각';
