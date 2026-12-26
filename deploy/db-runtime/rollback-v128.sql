-- V128을 되돌린다. 모바일 기기 표를 지운다. V127 이하 상태는 유지되며 V127까지만 아는 앱이 그대로 동작한다(그 앱은 이 표를 읽지 않는다).
-- 표가 지워지면 등록된 기기 정보가 되살릴 수 없게 사라지고 앱은 기기를 다시 등록해야 한다. V128을 아는 앱이 떠 있는 동안 실행하면 기기 API와 세션 종료의 기기 삭제가 실패하므로 이전 이미지로 먼저 되돌린 뒤 실행한다.
-- 실행 뒤 flyway_schema_history의 128 행과 하한 파일(minimum-runtime-schema)·sairo-split-grants-through 표지는 별도 절차로 맞춘다(코드 대조, 운영에서 시험된 적 없음).
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP TABLE IF EXISTS public.mobile_device;
COMMIT;
