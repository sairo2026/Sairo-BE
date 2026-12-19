BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '5s';

-- 기존 고객 투영을 모두 만든 시점에 V112와 같은 잠금 순서로 병합 행의 표식만 보정한다.
LOCK TABLE public.customer, public.customer_merge_log IN SHARE ROW EXCLUSIVE MODE;

UPDATE public.customer_exact_search_row r
SET merged_member = true
FROM public.customer_merge_log l
WHERE l.merged_customer_id = r.id AND l.merged_office_id = r.office_id AND NOT r.merged_member;

UPDATE public.customer_exact_search_row r
SET merged_member = false
WHERE r.merged_member AND NOT EXISTS (
    SELECT FROM public.customer_merge_log l
    WHERE l.merged_customer_id = r.id AND l.merged_office_id = r.office_id
);

COMMIT;
