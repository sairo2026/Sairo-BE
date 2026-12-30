WITH stale AS (
    SELECT c.id,
           max(a.revocation_recorded_at) AS revoked_at,
           (SELECT max(h.effective_at)
            FROM public.visit_coordination_status_history h
            WHERE h.coordination_id = c.id AND h.to_status = 'CONFIRMED') AS confirmed_at
    FROM public.visit_coordination c
    JOIN public.visit_schedule_item i ON i.coordination_id = c.id
    JOIN public.visit_request r ON r.id = i.confirmed_request_id
    JOIN public.property_access_approval a ON a.id = r.approval_id
    WHERE c.status = 'CONFIRMED'
      AND i.result = 'SCHEDULED'
      AND i.scheduled_end_at > now()
      AND a.revoked_at IS NOT NULL
    GROUP BY c.id
)
SELECT count(*) FILTER (
           WHERE confirmed_at >= revoked_at
             AND confirmed_at >= :'from_at'::timestamptz
             AND confirmed_at < :'to_at'::timestamptz) AS confirmed_during_count,
       count(*) FILTER (
           WHERE confirmed_at >= revoked_at
             AND (confirmed_at < :'from_at'::timestamptz
                  OR confirmed_at >= :'to_at'::timestamptz)) AS confirmed_outside_count,
       count(*) FILTER (
           WHERE confirmed_at IS NULL OR confirmed_at < revoked_at) AS revoked_later_count
FROM stale
