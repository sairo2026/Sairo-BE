BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '10s';
WITH span AS (
  SELECT timestamptz '2026-01-01 00:00:00+09' AS started,
         timestamptz '2026-01-01 00:20:00+09' AS old_down
)
SELECT
  (SELECT count(*) FROM guest_email_suppression s, span
    WHERE s.recorded_at BETWEEN span.started AND span.old_down) AS refusals_kept,
  (SELECT count(*) FROM guest_email_suppression s
     JOIN customer c ON c.id = s.customer_id AND c.office_id = s.office_id, span
    WHERE s.recorded_at BETWEEN span.started AND span.old_down
      AND c.deleted_at IS NOT NULL) AS refusals_kept_archived,
  (SELECT count(*) FROM guest_email_delivery_feedback d
     JOIN office o ON o.id = d.office_id
    WHERE d.outcome IN (6, 7) AND o.closed_at IS NULL
      AND NOT EXISTS (
        SELECT 1 FROM guest_email_suppression s
        WHERE s.office_id = d.office_id AND s.customer_id = d.customer_id
          AND s.recipient_hash = d.recipient_hash)) AS refused_without_block,
  (SELECT count(*) FROM guest_email_delivery_feedback d
     JOIN customer c ON c.id = d.customer_id AND c.office_id = d.office_id, span
    WHERE d.outcome <= 5 AND d.created_at <= span.old_down
      AND c.deleted_at <= span.old_down) AS possible_losses,
  (SELECT count(*) FROM customer_merge_log m
    WHERE m.office_id <> m.merged_office_id) AS cross_office_merges;
COMMIT;
