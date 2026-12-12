-- 계약·수락 건 도입 문의는 지우지 않고 식별정보를 비우는 것으로 바뀐 보관 규칙 설명을 맞춘다.
-- 이미 적용된 V78 행의 설명 문구만 갱신하며, 운영자가 설명을 바꿨다면 건드리지 않는다.
UPDATE legal_retention_rule
SET basis_note = '내부 기준(DOCS 내부 검토 2026-12-12). 문의가 종료되면 5일 안에 파기한다. 계약 체결·수락 견적·청구서에 연결된 견적이 있는 문의는 행을 지우지 않고 신청자 이름·이메일·연락처·회사명·문의 본문·메모·자유 입력 계약서 번호를 비우며 연결 키·상태·시각·견적만 남긴다',
    updated_at = now(),
    version = version + 1
WHERE rule_code = 'ENTERPRISE_LEAD_CLOSED'
  AND basis_note = '내부 기준(DOCS 내부 검토 2026-12-12). 문의가 종료되면 5일 안에 파기한다. 계약 체결·수락 견적·청구서에 연결된 견적이 있는 문의는 지우지 않는다';

UPDATE legal_retention_rule
SET basis_note = '내부 기준(DOCS 내부 검토 2026-12-12). 종료되지 않은 문의는 마지막 응대(상태 변경 이력, 메모·열람·알림 제외) 뒤 1년을 넘기지 않는다. 계약 체결·수락 견적·청구서에 연결된 문의는 같은 기한에 행을 지우지 않고 식별정보와 자유 입력 계약서 번호만 비운다',
    updated_at = now(),
    version = version + 1
WHERE rule_code = 'ENTERPRISE_LEAD'
  AND basis_note = '내부 기준(DOCS 내부 검토 2026-12-12). 종료되지 않은 문의는 마지막 응대(상태 변경 이력, 메모·열람·알림 제외) 뒤 1년을 넘기지 않는다';
