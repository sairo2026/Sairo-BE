BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '10s';
WITH entries AS (
  SELECT 'suppression' AS source, s.office_id, s.customer_id, s.cause AS code
  FROM guest_email_suppression s
  UNION ALL
  SELECT 'feedback', d.office_id, d.customer_id, d.outcome
  FROM guest_email_delivery_feedback d
)
SELECT now() AS checked_at, r.source, r.code,
       count(*) AS total,
       count(*) FILTER (WHERE c.deleted_at IS NOT NULL) AS archived_customer,
       count(*) FILTER (WHERE EXISTS (
         SELECT 1 FROM customer_merge_log m
         WHERE m.office_id = r.office_id AND m.merged_customer_id = r.customer_id)) AS merged_customer,
       count(*) FILTER (WHERE o.closed_at IS NOT NULL) AS closed_office
FROM entries r
JOIN customer c ON c.id = r.customer_id AND c.office_id = r.office_id
JOIN office o ON o.id = r.office_id
GROUP BY r.source, r.code
ORDER BY r.source, r.code;
COMMIT;
