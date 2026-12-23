-- V120을 되돌린다. 보관 기한 표 두 개와 import_batch.file_deleted_at 열, 규칙 두 건을 지운다. V119 상태는 유지되며 V119까지만 아는 앱이 그대로 동작한다.
-- 파일을 이미 지운 뒤 되돌리면 이전 앱은 지워진 원본을 읽으려다 실패하므로 삭제 스위치를 먼저 끄고 file_deleted_at이 찬 이전 건을 확인한다.
-- 이미 지운 파일은 되살릴 수 없고 이 파일은 파일을 만들거나 지우지 않는다. 삭제 기록(stored_file_retention_event)이 함께 사라지므로 실행 전에 필요한 기록을 따로 보관한다.
-- 실행 뒤 flyway_schema_history의 120 행을 별도 절차로 지운다. 지우지 않으면 deploy.sh가 V119 이미지를 'exceeds the target runtime coverage'로 거부하고,
-- 새 이미지를 다시 배포해도 V120이 이미 적용된 것으로 보여 다시 적용되지 않은 채 표가 없는 상태로 남는다.
-- 순서: 하한 파일(minimum-runtime-schema)이 이미지의 적용 범위보다 높으면 deploy.sh가 이력 검사보다 먼저 거부한다. 이 SQL은 하한 파일과 sairo-split-grants-through 표지를 바꾸지 않는다.
-- 이전 이미지를 배포하려면 하한 파일을 사전에 낮추고 이력을 지운 뒤 split-apply.sh apply로 표지를 다시 맞춰야 한다(코드 대조, 운영에서 시험된 적 없음).
BEGIN;
SET LOCAL lock_timeout = '3s';
SELECT pg_advisory_xact_lock(hashtextextended('deletion-hold-scope', 0));
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM public.stored_file_retention WHERE status = 'PENDING' AND hold_until > now()) THEN
        RAISE EXCEPTION 'V120 rollback refused: active file retention holds exist. Release them or stop the matching office purges first.';
    END IF;
END
$$;
DROP TABLE IF EXISTS public.stored_file_retention_event;
DROP TABLE IF EXISTS public.stored_file_retention_scope;
DROP TABLE IF EXISTS public.stored_file_retention;
ALTER TABLE public.import_batch DROP COLUMN IF EXISTS file_deleted_at;
DELETE FROM public.legal_retention_rule WHERE rule_code IN ('OFFICE_REGISTRATION_EVIDENCE', 'IMPORT_SOURCE_FILE');
COMMIT;
