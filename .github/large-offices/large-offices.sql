-- 읽기 전용. 큰 파일이 끝나지 않은 사무소를 본다. 사무소 번호, 상태, 시작 시각(한국 시각), 줄 수만 나온다.
-- 파일 이름과 고객 자료는 나오지 않는다. 보통 크기 파일의 가져오기와 서류, 사진 올리기는 빼고 보인다.
-- tools/ro1.py로 돌린다. 큰 파일 표가 없는 V132에서도 돈다. 마지막 줄에 end reached가 있어야 쓴다.
SET LOCAL lock_timeout = '2s';
DO $$
DECLARE answer text := '없음(큰 파일 표가 아직 없음)';
BEGIN
    IF to_regclass('public.import_upload') IS NOT NULL THEN
        WITH big AS (
            SELECT u.office_id, u.session_id, u.status, u.failure_code, u.created_at, u.total_rows
              FROM public.import_upload u WHERE coalesce(to_jsonb(u) ->> 'kind', 'IMPORT') = 'IMPORT'
        ), item (office_id, place, state, started, line_count) AS (
            SELECT office_id, 1, '큰 파일 올리는 중', created_at, total_rows::bigint FROM big WHERE status = 'UPLOADING'
            UNION ALL
            SELECT office_id, 2, '큰 파일 나누는 중', created_at, total_rows::bigint FROM big WHERE status = 'SPLITTING'
            UNION ALL
            SELECT office_id, 3, '시트 고르기를 기다리는 중', created_at, total_rows::bigint FROM big
             WHERE status = 'FAILED' AND failure_code = 'SHEET_REQUIRED'
            UNION ALL
            SELECT s.office_id, 4, '큰 파일이 든 묶음 실행 중', s.run_requested_at,
                   (SELECT sum(b.row_count) FROM public.import_batch b WHERE b.id = ANY (s.run_batch_ids))
              FROM public.import_session s
             WHERE s.status = 'RUNNING' AND EXISTS (SELECT FROM big WHERE big.session_id = s.id)
            UNION ALL
            SELECT b.office_id, 5, '그 묶음의 가져오기 실행 중', b.executed_at, b.row_count::bigint
              FROM public.import_batch b
             WHERE b.status = 'EXECUTING' AND EXISTS (SELECT FROM big WHERE big.session_id = b.session_id)
        )
        SELECT coalesce(string_agg(concat_ws('|', '사무소 ' || office_id, state,
                   coalesce(to_char(started AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS'), '-'),
                   coalesce(line_count::text, '-')), chr(10) ORDER BY office_id, place, started, line_count), '없음')
          INTO answer FROM item;
    END IF;
    PERFORM set_config('sairo.large_offices', answer, true);
END $$;
SELECT current_setting('sairo.large_offices');
SELECT 'end reached', now();
