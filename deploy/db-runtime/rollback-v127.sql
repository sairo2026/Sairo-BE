-- V127을 되돌린다. 업무 배정 이력과 공동 담당 표를 지운다. V126 이하 상태는 유지되며 V126까지만 아는 앱이 그대로 동작한다(그 앱은 이 표를 읽지 않는다).
-- 표가 지워지면 배정자·원본 소유자 기록과 공동 담당 지정이 되살릴 수 없게 사라진다. V127을 아는 앱이 떠 있는 동안 실행하면 업무·고객·매물 담당자 변경과 업무 목록이 실패하므로 이전 이미지로 먼저 되돌린 뒤 실행한다.
-- V128이 이미 적용됐다면 먼저 되돌린다. 실행 뒤 flyway_schema_history의 127 행과 하한 파일(minimum-runtime-schema)·sairo-split-grants-through 표지는 별도 절차로 맞춘다(코드 대조, 운영에서 시험된 적 없음).
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP TABLE IF EXISTS public.work_share;
DROP TABLE IF EXISTS public.work_assignment_event;
COMMIT;
