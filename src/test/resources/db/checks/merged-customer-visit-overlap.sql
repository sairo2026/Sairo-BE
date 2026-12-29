WITH RECURSIVE merges AS (
    SELECT primary_customer_id
    FROM public.customer_merge_log
    WHERE executed_at >= :'from_at'::timestamptz
      AND executed_at < :'to_at'::timestamptz
), up(id, depth) AS (
    SELECT DISTINCT primary_customer_id, 0 FROM merges
    UNION ALL
    SELECT l.primary_customer_id, up.depth + 1
    FROM up
    JOIN public.customer_merge_log l ON l.merged_customer_id = up.id
    WHERE up.depth < 50
), down(root_id, id, depth) AS (
    SELECT DISTINCT up.id, up.id, 0
    FROM up
    WHERE NOT EXISTS (
        SELECT FROM public.customer_merge_log l WHERE l.merged_customer_id = up.id)
    UNION ALL
    SELECT down.root_id, l.merged_customer_id, down.depth + 1
    FROM down
    JOIN public.customer_merge_log l ON l.primary_customer_id = down.id
    WHERE down.depth < 50
), visits AS MATERIALIZED (
    SELECT down.root_id, i.id, i.scheduled_start_at AS starts_at,
           GREATEST(i.scheduled_end_at, i.travel_ends_at) AS busy_until
    FROM down
    JOIN public.visit_coordination c ON c.customer_id = down.id
    JOIN public.visit_schedule_item i ON i.coordination_id = c.id
    WHERE i.result = 'SCHEDULED'
      AND i.scheduled_start_at IS NOT NULL
      AND i.scheduled_end_at IS NOT NULL
)
SELECT (SELECT count(*) FROM merges) AS merge_count,
       (SELECT count(*)
        FROM visits v
        WHERE EXISTS (
            SELECT FROM visits o
            WHERE o.root_id = v.root_id
              AND o.id <> v.id
              AND v.starts_at < o.busy_until
              AND o.starts_at < v.busy_until)) AS overlapping_visit_count;
