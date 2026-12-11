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
    ('ENTERPRISE_LEAD', '도입 문의와 견적·상태 이력', 365, 'LAST_RESPONSE_AT', '내부 권장 상한. 마지막 응대(문의 행의 마지막 갱신) 뒤 1년. 계약 체결 건과 청구서에 연결된 견적이 있는 문의는 지우지 않는다. 목적 달성 직후 삭제 시점은 DOCS 결정 필요', 'ASSUMPTION'),
    ('CUSTOMER_VISIT_PREFERENCE_IDLE', '고객 기본 방문 선호(마지막 사용 후)', 365, 'LAST_USED_AT', '내부 권장 상한. 마지막으로 저장·갱신한 날부터 1년. 철회된 선호는 기간과 관계없이 지운다. 마지막 사용일의 정의는 DOCS 결정 필요', 'ASSUMPTION'),
    ('GUEST_CONSENT_EVIDENCE', '비회원 선택 동의 증거(철회 후)', 1095, 'WITHDRAWN_AT', '내부 권장 보관 기간. 마지막 기록이 철회인 정보주체·목적 묶음만 철회 뒤 기간이 지나면 지운다. 유효한 동의의 증거는 지우지 않는다', 'ASSUMPTION'),
    ('OFFICE_SUBPROCESSING_CONSENT_EVENT', '사무소 재위탁 동의 증거(철회 후)', 1095, 'WITHDRAWN_AT', '내부 권장 보관 기간. 마지막 기록이 철회인 사무소·목적 묶음만 철회 뒤 기간이 지나면 지운다. 유효한 동의의 증거는 지우지 않는다', 'ASSUMPTION')
ON CONFLICT (rule_code) DO NOTHING;
