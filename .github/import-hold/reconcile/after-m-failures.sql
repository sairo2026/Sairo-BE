-- 읽기 전용. 행 번호와 상태만 나온다. 이름, 연락처, 사무소 번호, 주문 번호, 금액은 나오지 않는다.
-- V132와 V169에서 그대로 돈다. M 시작 직전부터 N 직전까지 10분마다 돌려 결과를 모두 파일로 남기고, 줄을 하나씩 대조한다.
-- 지금 상태만 보인다. 다시 처리돼 덮인 실패는 서버 로그로 본다(after_m_logs.py).
-- F5 끝의 부호: not-sent는 결제사에 보내지 않고 끝낸 시도, before-send는 보내기 전 표시가 남은 시도, closed는 주문 조회나 운영자가 닫은 시도, answered는 그 밖의 사유가 적힌 시도.
-- 기준 시각은 아래 since 한 곳이다. 1/3 창의 시작이다.
-- total 줄의 숫자와 같은 이름의 줄 수가 같아야 한다. 마지막 줄에 end reached가 없으면 쓰지 않는다.

BEGIN READ ONLY;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '2s';

WITH since (start) AS (
    VALUES (timestamptz '2027-01-03 00:00:00+09')
), item AS (
    SELECT 'F1 import row' AS kind, r.id, 'batch ' || r.batch_id || ' row ' || r.source_row_number || ' ' || b.status
               || ' ' || split_part(coalesce(r.failure_reason, 'no reason'), ':', 1) AS detail, r.updated_at AS moment
      FROM public.import_row_result r JOIN public.import_batch b ON b.id = r.batch_id, since
     WHERE r.result = 'FAILED' AND r.updated_at >= since.start
    UNION ALL
    SELECT 'F2 import batch', b.id, b.status || ' failed_count ' || coalesce(b.failed_count, 0) || ' failed rows '
               || (SELECT count(*) FROM public.import_row_result r WHERE r.batch_id = b.id AND r.result = 'FAILED')
               || CASE WHEN b.failure_reason IS NULL THEN '' ELSE ' with reason' END, b.updated_at
      FROM public.import_batch b, since
     WHERE b.updated_at >= since.start AND (b.status IN ('FAILED', 'EXECUTING') OR coalesce(b.failed_count, 0) > 0)
    UNION ALL
    SELECT 'F3 export', e.id, e.scope || ' ' || e.status, e.updated_at
      FROM public.export_job e, since
     WHERE e.status <> 'COMPLETED' AND e.updated_at >= since.start
    UNION ALL
    SELECT 'F4 job', j.id, j.job_name || ' ' || j.status || ' attempts ' || j.attempt_count || ' ' || coalesce(j.error_code, '-'),
           coalesce(j.finished_at, j.started_at)
      FROM public.system_job_run j, since
     WHERE j.status = 'RUNNING' OR (coalesce(j.finished_at, j.started_at) >= since.start AND (j.status = 'FAILED' OR j.attempt_count > 1))
    UNION ALL
    SELECT 'F5 payment attempt', a.id, 'invoice ' || a.invoice_id || ' ' || i.status || ' attempt ' || a.attempt_no || ' ' || a.result
               || ' ' || coalesce(a.failure_category, '-') || ' '
               || CASE WHEN a.failure_reason IS NULL THEN '-'
                       WHEN a.failure_reason = 'NOT_SENT_BY_FINAL_CHECK' THEN 'not-sent'
                       WHEN a.failure_reason LIKE 'NOT#_SENT#_YET %' ESCAPE '#' THEN 'before-send'
                       WHEN a.failure_reason IN ('CLOSED_BY_ORDER_INQUIRY', 'RELEASED_BY_OPERATOR') THEN 'closed'
                       ELSE 'answered' END, coalesce(a.resolved_at, a.attempted_at)
      FROM public.billing_charge_attempt a JOIN public.billing_invoice i ON i.id = a.invoice_id, since
     WHERE a.result IN ('PROCESSING', 'VERIFYING') OR coalesce(a.resolved_at, a.attempted_at) >= since.start
    UNION ALL
    SELECT 'F6 invoice without attempt', i.id, i.invoice_kind || ' ' || i.status, i.created_at
      FROM public.billing_invoice i, since
     WHERE i.created_at >= since.start AND i.status <> 'PAID'
       AND NOT EXISTS (SELECT 1 FROM public.billing_charge_attempt a WHERE a.invoice_id = i.id)
), kinds (kind) AS (
    VALUES ('F1 import row'), ('F2 import batch'), ('F3 export'), ('F4 job'), ('F5 payment attempt'), ('F6 invoice without attempt')
)
SELECT kind, id::text AS id, detail, to_char(moment AT TIME ZONE 'Asia/Seoul', 'MM-DD HH24:MI:SS') AS seen FROM item
UNION ALL
SELECT k.kind, 'total', (SELECT count(*) FROM item WHERE item.kind = k.kind)::text, '' FROM kinds k
ORDER BY 1, 4, 2;

COMMIT;
SELECT 'end reached', now();
