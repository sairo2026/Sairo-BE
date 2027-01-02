-- 읽기 전용. 적용을 보내기 직전에 돌린다. 이전 계정으로 돌린다. V132와 V169에서 모두 돈다.
-- 건수와 배치 이름만 나온다. 줄마다 값, 그리고 설정 적용 / M / N의 판정이 나온다.
-- 보낼 단계의 칸이 모두 '통과'나 '-'여야 한다. '멈춤'이면 보내지 않는다.
-- W2는 짧은 예약 작업의 잠금을 이름만 보이고 막지 않는다. 배포 스크립트가 기다리기 때문이다. 6분 넘게 잡힌 잠금만 막는다.
-- running_work.py로 돌린다. W1~W12가 한 번씩 다 나오고 마지막 줄에 end reached가 있어야 쓴다.
BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '2s';
DO $$
BEGIN
    PERFORM set_config('sairo.open_before', coalesce((SELECT string_agg(virtualtransaction, ',') FROM pg_locks
        WHERE locktype = 'virtualxid' AND granted AND pid <> pg_backend_pid()), ''), true);
    PERFORM pg_sleep(10);
END $$;

WITH batch AS (
    SELECT greatest(b.updated_at, (SELECT max(r.updated_at) FROM public.import_row_result r WHERE r.batch_id = b.id)) AS last_change
      FROM public.import_batch b WHERE b.status = 'EXECUTING'
), recent AS (
    SELECT count(*) AS n, ceil(extract(epoch FROM max(last_change) + interval '60 minutes' - now()) / 60)::int AS wait
      FROM batch WHERE last_change >= now() - interval '60 minutes'
), held AS (
    SELECT name, greatest(floor(extract(epoch FROM timezone('utc', now()) - locked_at) / 60)::int, 0) AS age, locked_at < timezone('utc', now()) - interval '6 minutes' AS slow
      FROM public.shedlock WHERE name <> 'billing-cycle' AND lock_until > timezone('utc', now())
), cycle AS (
    SELECT count(*) AS n, max(ceil(extract(epoch FROM lock_until - timezone('utc', now())) / 60)::int) AS wait
      FROM public.shedlock
     WHERE name = 'billing-cycle'
       AND (lock_until > timezone('utc', now())
         OR (lock_until - locked_at >= interval '29 minutes' AND lock_until > timezone('utc', now()) - interval '60 minutes'))
), sending AS (
    SELECT (SELECT count(*) FROM pg_locks l JOIN pg_stat_activity s ON s.pid = l.pid
             WHERE l.locktype = 'advisory' AND l.granted AND l.mode = 'ShareLock' AND s.application_name = 'sairo-payment-send-lock')
         + (SELECT count(*) FROM public.billing_charge_attempt WHERE result = 'PROCESSING' AND attempted_at >= now() - interval '5 minutes')
         + (SELECT count(*) FROM public.refund_request WHERE status = 'PROCESSING' AND pg_requested_at >= now() - interval '5 minutes') AS n,
           (SELECT count(*) FROM public.system_job_run
             WHERE job_name = 'import-support-payment' AND status = 'RUNNING' AND started_at >= now() - interval '70 minutes') AS support
), waiting AS (
    SELECT count(*) AS n, coalesce(ceil(extract(epoch FROM now() - min(created_at)) / 60)::int, 0) AS age
      FROM public.export_job WHERE status = 'PENDING'
), history AS (
    SELECT coalesce(max(version::int) FILTER (WHERE success AND version ~ '^[0-9]+$'), 0) AS top, count(*) FILTER (WHERE NOT success) AS failed,
           coalesce(substring(obj_description('public.flyway_schema_history'::regclass, 'pg_class') FROM '-through=([0-9]+)$')::int, -1) AS granted
      FROM public.flyway_schema_history
), role AS (
    SELECT r.rolname, r.rolconnlimit AS most,
           CASE WHEN r.rolconnlimit < 0 THEN 1000 ELSE greatest(r.rolconnlimit - (SELECT count(*) FROM pg_stat_activity a WHERE a.usesysid = r.oid), 0) END AS free
      FROM pg_roles r WHERE r.rolname IN ('sairo_member_runtime', 'sairo_operator_runtime')
), pair AS (
    SELECT coalesce(max(most) FILTER (WHERE rolname = 'sairo_member_runtime'), 0) AS member, coalesce(max(most) FILTER (WHERE rolname = 'sairo_operator_runtime'), 0) AS operator,
           coalesce(max(free) FILTER (WHERE rolname = 'sairo_member_runtime'), 0) AS member_free, coalesce(max(free) FILTER (WHERE rolname = 'sairo_operator_runtime'), 0) AS operator_free
      FROM role
), long AS (
    SELECT count(DISTINCT l.pid) AS n FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid
     WHERE l.locktype = 'virtualxid' AND l.granted AND a.datname = current_database() AND a.usename NOT IN (session_user, 'rdsadmin')
       AND l.virtualtransaction = ANY (string_to_array(current_setting('sairo.open_before'), ','))
), line (item, value, setting, m, n) AS (
    SELECT 'W1 진행 중인 가져오기', n || CASE WHEN n > 0 THEN ' (멈춘 것이면 ' || wait || '분 뒤부터 세지 않음)' ELSE '' END, n = 0, n = 0, n = 0 FROM recent
    UNION ALL
    SELECT 'W2 배치 잠금(6분 넘은 것만 막음)', count(*) || ', 6분 넘은 것 ' || count(*) FILTER (WHERE slow) || coalesce(' (' || string_agg(name || ' ' || age || '분째', ', ' ORDER BY name) || ')', ''),
           count(*) FILTER (WHERE slow) = 0, count(*) FILTER (WHERE slow) = 0, count(*) FILTER (WHERE slow) = 0 FROM held
    UNION ALL
    SELECT 'W3 청구 주기 배치', n || CASE WHEN n > 0 THEN ' (남은 분 ' || wait || ')' ELSE '' END, n = 0, n = 0, n = 0 FROM cycle
    UNION ALL
    SELECT 'W4 보내는 중인 결제와 환불', n::text, n = 0, n = 0, n = 0 FROM sending
    UNION ALL
    SELECT 'W5 실행 중인 가져오기 지원 결제', support::text, support = 0, support = 0, support = 0 FROM sending
    UNION ALL
    SELECT 'W6 대기 중인 내보내기', n || CASE WHEN n > 0 THEN ' (가장 오래된 것 ' || age || '분)' ELSE '' END, NULL, n = 0, n = 0 FROM waiting
    UNION ALL
    SELECT 'W7 DB 버전', top::text, top = 132, top BETWEEN 132 AND 169, top = 169 FROM history
    UNION ALL
    SELECT 'W8 실패한 이력, 권한 표시', failed || ', ' || granted, failed = 0 AND granted = top, failed = 0 AND granted = top, failed = 0 AND granted = top FROM history
    UNION ALL
    SELECT 'W9 연결 한도(회원, 운영)', member || ', ' || operator, (member < 0 OR member >= 30) AND (operator < 0 OR operator >= 20), (member < 0 OR member >= 30) AND (operator < 0 OR operator >= 20), (member < 0 OR member >= 30) AND (operator < 0 OR operator >= 20) FROM pair
    UNION ALL
    SELECT 'W10 남은 연결(회원, 운영)', member_free || ', ' || operator_free, member_free >= 7 AND operator_free >= 4, member_free >= 7 AND operator_free >= 4, member_free >= 7 AND operator_free >= 4 FROM pair
    UNION ALL
    SELECT 'W11 10초 넘게 열린 거래', n::text, n = 0, n = 0, n = 0 FROM long
    UNION ALL
    SELECT 'W12 이전 계정을 쓰는 다른 접속', count(*)::text, count(*) = 0, count(*) = 0, count(*) = 0 FROM pg_stat_activity
     WHERE datname = current_database() AND usename = session_user AND backend_type = 'client backend' AND pid <> pg_backend_pid()
)
SELECT item, value,
       '설정 적용 ' || CASE setting WHEN true THEN '통과' WHEN false THEN '멈춤' ELSE '-' END AS setting,
       'M ' || CASE m WHEN true THEN '통과' ELSE '멈춤' END AS m,
       'N ' || CASE n WHEN true THEN '통과' ELSE '멈춤' END AS n
  FROM line ORDER BY substring(item FROM '^W([0-9]+)')::int;
COMMIT;
SELECT 'end reached', now();
