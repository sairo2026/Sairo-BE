SELECT 'invoice ' || office_id || ' ' || billing_period_start || ' x' || count(*) FROM billing_invoice
 WHERE invoice_kind = 'SUBSCRIPTION' AND status <> 'CANCELLED' GROUP BY office_id, subscription_id, billing_period_start HAVING count(*) > 1
UNION ALL
SELECT 'notice ' || coalesce(office_id, 0) || ' ' || notification_type || ' ' || left(message, 60) || ' x' || count(*) FROM notification
 GROUP BY office_id, recipient_user_id, notification_type, message, target_type, target_id, (created_at AT TIME ZONE 'Asia/Seoul')::date HAVING count(*) > 1
UNION ALL
SELECT 'send ' || delivery_id || ' x' || count(*) FROM audit.send_event GROUP BY delivery_id HAVING count(*) > 1
UNION ALL
SELECT 'followup ' || contract_id || ' ' || task_type || ' x' || count(*) FROM contract_followup_task GROUP BY contract_id, task_type HAVING count(*) > 1
UNION ALL
SELECT 'task ' || office_id || ' ' || source_type || ' ' || coalesce(source_id, 0) || ' x' || count(*) FROM task
 WHERE source_type <> 'MANUAL' GROUP BY office_id, source_type, source_id, title, due_date HAVING count(*) > 1
UNION ALL
SELECT 'renewal consent ' || office_id || ' x' || count(*) FROM billing_flat_rate_paid_consent
 WHERE statement_version = 'LAUNCH_RENEWAL_CONSENT_V2' GROUP BY office_id HAVING count(*) > 1
UNION ALL
SELECT 'contract ' || office_id || ' x' || count(*) FROM billing_flat_rate_contract GROUP BY office_id, contract_round HAVING count(*) > 1
UNION ALL
SELECT 'benefit ' || office_id || ' x' || count(*) FROM billing_launch_paid_promotion_benefit GROUP BY office_id HAVING count(*) > 1;
