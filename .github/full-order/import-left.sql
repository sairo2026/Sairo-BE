-- 읽기 전용. 서버를 바꾸기 직전에 도는 가져오기가 얼마나 남았는지 본다. V132와 V169에서 모두 돈다.
-- 건수, 줄 수, 분만 나온다. 사무소, 파일 이름, 번호는 나오지 않는다.
-- G1, G3, G4가 0이면 남은 가져오기가 없다. G7은 최근 10분의 속도로 나눈 어림이라 두 배로 잡는다.
-- import_left.py로 돌린다. G1~G7이 한 번씩 나오고 마지막 줄에 end reached가 있어야 쓴다.
BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '2s';
DO $$
DECLARE files bigint := 0; lines bigint := 0; splitting bigint := 0;
BEGIN
    IF to_regclass('public.import_session') IS NOT NULL THEN
        SELECT count(*), coalesce(sum(b.row_count), 0) INTO files, lines
          FROM public.import_session s
          CROSS JOIN LATERAL unnest(s.run_batch_ids) WITH ORDINALITY AS f(batch_id, place)
          JOIN public.import_batch b ON b.id = f.batch_id
         WHERE s.status = 'RUNNING' AND f.place > s.run_position;
        SELECT count(*) INTO splitting FROM public.import_upload WHERE status = 'SPLITTING';
    END IF;
    PERFORM set_config('sairo.waiting_files', files::text, true), set_config('sairo.waiting_lines', lines::text, true),
            set_config('sairo.splitting', splitting::text, true);
END $$;

WITH running AS (
    SELECT b.id, b.row_count, b.executed_at FROM public.import_batch b WHERE b.status = 'EXECUTING'
), seen AS (
    SELECT b.id, count(r.id) FILTER (WHERE r.result <> 'FAILED' OR b.executed_at IS NULL OR r.updated_at > b.executed_at) AS done,
           count(r.id) FILTER (WHERE r.updated_at >= now() - interval '10 minutes') AS recent,
           min(r.updated_at) FILTER (WHERE r.updated_at >= now() - interval '10 minutes') AS since
      FROM running b LEFT JOIN public.import_row_result r ON r.batch_id = b.id GROUP BY b.id
), total AS (
    SELECT count(*) AS n, coalesce(sum(greatest(coalesce(b.row_count, 0) - s.done, 0)), 0) AS remaining,
           coalesce(sum(s.recent), 0) AS recent, greatest(extract(epoch FROM now() - min(s.since)) / 60, 0.5) AS span
      FROM running b JOIN seen s ON s.id = b.id
), waiting AS (
    SELECT current_setting('sairo.waiting_files')::bigint AS files, current_setting('sairo.waiting_lines')::bigint AS lines,
           current_setting('sairo.splitting')::bigint AS splitting
), line (item, value) AS (
    SELECT 'G1 실행 중인 가져오기', n::text FROM total
    UNION ALL
    SELECT 'G2 실행 중인 것에 남은 줄', remaining::text FROM total
    UNION ALL
    SELECT 'G3 묶음에서 차례를 기다리는 파일', files::text FROM waiting
    UNION ALL
    SELECT 'G4 나누는 중인 큰 파일', splitting::text FROM waiting
    UNION ALL
    SELECT 'G5 기다리는 파일의 줄', lines::text FROM waiting
    UNION ALL
    SELECT 'G6 최근 10분에 처리한 줄', recent::text FROM total
    UNION ALL
    SELECT 'G7 끝날 때까지 남은 분(어림)', CASE WHEN total.remaining + waiting.lines = 0 THEN '0' WHEN total.recent = 0 THEN '-'
           ELSE ceil((total.remaining + waiting.lines) * total.span / total.recent)::text END FROM total, waiting
)
SELECT item, value FROM line ORDER BY item;
COMMIT;
SELECT 'end reached', now();
