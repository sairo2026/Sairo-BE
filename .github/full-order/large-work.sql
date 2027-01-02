-- 읽기 전용. 큰 파일 가져오기를 끄기 전, 그리고 N보다 앞 판으로 되돌리기 전에 돌린다. V142 이상의 DB에서만 돈다.
-- 건수와 지난 분만 나온다. 사무소, 파일 이름, 번호는 나오지 않는다.
-- L2, L3, L4가 0이어야 한다. L1은 아직 다 올리지 않은 파일이라 막지 않고 보이기만 한다.
-- large_work.py로 돌린다. L1~L4가 한 번씩 나오고 마지막 줄에 end reached가 있어야 쓴다.
BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '2s';
WITH upload AS (
    SELECT status, coalesce(heartbeat_at, updated_at) AS moment FROM public.import_upload WHERE status IN ('UPLOADING', 'SPLITTING')
), line (item, n, moment) AS (
    SELECT 'L1 올리는 중인 파일', count(*), max(moment) FROM upload WHERE status = 'UPLOADING'
    UNION ALL
    SELECT 'L2 나누는 중인 파일', count(*), max(moment) FROM upload WHERE status = 'SPLITTING'
    UNION ALL
    SELECT 'L3 실행 중인 묶음', count(*), max(updated_at) FROM public.import_session WHERE status = 'RUNNING'
    UNION ALL
    SELECT 'L4 실행 중인 가져오기', count(*), max(updated_at) FROM public.import_batch WHERE status = 'EXECUTING'
)
SELECT item, n, coalesce(greatest(floor(extract(epoch FROM now() - moment) / 60)::int, 0)::text, '-') FROM line ORDER BY item;
COMMIT;
SELECT 'end reached', now();
