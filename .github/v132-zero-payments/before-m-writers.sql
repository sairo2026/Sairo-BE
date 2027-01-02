-- 읽기 전용. 건수만 나온다. 이름, 연락처, 사무소 번호는 나오지 않는다.
-- V132 구조에서 돈다. M을 시작하기 직전에 돌린다.
-- 기준: A, B, C 줄이 모두 0. 하나라도 0이 아니면 기다렸다가 다시 돌린다.
-- R 줄은 참고이며 기준이 아니다.
-- 앞으로 1시간은 질의를 돌린 시각부터 센다.

BEGIN READ ONLY;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '2s';

WITH test_office AS (
    SELECT o.id
      FROM public.office o
     WHERE o.internal_test_id IS NOT NULL
        OR 'CLASSIFY' = (SELECT e.action
                           FROM public.billing_internal_test_office_event e
                          WHERE e.office_id = o.id
                          ORDER BY e.id DESC LIMIT 1)
), due AS (
    SELECT 'first' AS kind, s.office_id,
           'first-charge:' || s.id || ':' || floor(extract(epoch FROM s.first_billing_scheduled_at))::bigint AS job_key
      FROM public.subscription s
     WHERE s.status = 'TRIAL' AND s.first_billing_scheduled_at <= now() + interval '1 hour'
    UNION ALL
    SELECT 'renewal', s.office_id,
           'renewal:' || s.id || ':' || floor(extract(epoch FROM s.current_period_end))::bigint
      FROM public.subscription s
     WHERE s.status = 'ACTIVE' AND s.current_period_end <= now() + interval '1 hour'
    UNION ALL
    SELECT 'retry', i.office_id,
           'retry:' || i.id || ':' || floor(extract(epoch FROM i.next_retry_at))::bigint
      FROM public.billing_invoice i
     WHERE i.status = 'FAILED' AND i.next_retry_at <= now() + interval '1 hour'
), marked AS (
    SELECT d.kind,
           d.office_id IN (SELECT id FROM test_office) AS internal_test,
           EXISTS (SELECT 1 FROM public.system_job_run j
                    WHERE j.idempotency_key = d.job_key AND j.status = 'SUCCESS') AS finished
      FROM due d
)
SELECT 'A1 1시간 안의 첫 자동 청구' AS item, count(*) AS count
  FROM marked WHERE kind = 'first' AND NOT internal_test AND NOT finished
UNION ALL
SELECT 'A2 1시간 안의 갱신 청구', count(*)
  FROM marked WHERE kind = 'renewal' AND NOT internal_test AND NOT finished
UNION ALL
SELECT 'A3 1시간 안의 실패 청구 재시도', count(*)
  FROM marked WHERE kind = 'retry' AND NOT internal_test AND NOT finished
UNION ALL
SELECT 'A4 지금 도는 청구 작업', count(*)
  FROM public.system_job_run
 WHERE status = 'RUNNING' AND job_name IN ('billing-first-charge', 'billing-renewal', 'billing-retry')
UNION ALL
SELECT 'B1 대기하거나 만드는 중인 내보내기', count(*)
  FROM public.export_job WHERE status = 'PENDING'
UNION ALL
SELECT 'C1 대기하거나 실행 중인 가져오기', count(*)
  FROM public.import_batch WHERE status = 'EXECUTING'
UNION ALL
SELECT 'R1 내부 시험 사무소의 1시간 안 청구(자동 청구 대상 아님)', count(*)
  FROM marked WHERE internal_test
UNION ALL
SELECT 'R2 기한은 지났지만 같은 키로 이미 끝나 다시 돌지 않는 청구', count(*)
  FROM marked WHERE NOT internal_test AND finished
UNION ALL
SELECT 'R3 사용자가 확인하지 않은 가져오기', count(*)
  FROM public.import_batch
 WHERE status IN ('UPLOADED', 'MAPPING', 'PREVIEW')
ORDER BY item;

COMMIT;
SELECT 'end reached', now();
