SELECT 'Q1 결제 사무소 수', count(*), CASE WHEN count(*) = 2 THEN '통과' ELSE '멈춤' END FROM subscription s WHERE s.status = 'ACTIVE' AND NOT billing_internal_test_office(s.office_id);
SELECT 'Q2 사무소별', left(md5(c.id::text), 6), s.status, c.plan_code, c.monthly_amount_won, c.promotion_first_amount_won, c.promotion_free_months, s.current_period_end, b.free_period_ends_at,
  (SELECT count(*) FROM billing_invoice i WHERE i.office_id = s.office_id AND i.status = 'PAID') AS paid,
  (SELECT count(*) FROM billing_invoice i WHERE i.office_id = s.office_id AND i.status <> 'PAID') AS other_invoices,
  (SELECT count(*) FROM office_membership m WHERE m.office_id = s.office_id AND m.status = 'APPROVED') AS members,
  CASE WHEN s.status = 'ACTIVE' AND s.past_due_since IS NULL AND s.suspended_at IS NULL AND s.ended_at IS NULL
         AND c.plan_code = 'PRO' AND c.monthly_amount_won = 59000 AND c.promotion_first_amount_won = 29500 AND c.promotion_free_months = 3
         AND s.current_period_end = b.free_period_ends_at AND s.current_period_end > now() + interval '90 days'
         AND billing_live_office_open(s.office_id)
         AND (SELECT count(*) FROM billing_invoice i WHERE i.office_id = s.office_id) = 1
         AND (SELECT count(*) FROM billing_invoice i WHERE i.office_id = s.office_id AND i.status = 'PAID' AND i.amount = 29500) = 1
         AND (SELECT count(*) FROM office_membership m WHERE m.office_id = s.office_id AND m.role = 'OWNER' AND m.status = 'APPROVED') = 1
         AND EXISTS (SELECT 1 FROM billing_customer k WHERE k.office_id = s.office_id AND k.billing_key_encrypted IS NOT NULL)
       THEN '통과' ELSE '멈춤' END
  FROM billing_flat_rate_contract c JOIN subscription s ON s.office_id = c.office_id LEFT JOIN billing_launch_paid_promotion_benefit b ON b.contract_id = c.id
 WHERE NOT billing_internal_test_office(s.office_id) AND left(md5(c.id::text), 6) IN ('@FIRST@', '@SECOND@') ORDER BY c.confirmed_at;
SELECT 'Q3 두 곳의 계약과 청구서 해시', left(md5(string_agg(md5(to_jsonb(c)::text), ',' ORDER BY c.id)), 16), (SELECT left(md5(string_agg(md5((to_jsonb(i) - 'service_period_end')::text), ',' ORDER BY i.id)), 16) FROM billing_invoice i WHERE i.office_id IN (SELECT x.office_id FROM billing_flat_rate_contract x WHERE left(md5(x.id::text), 6) IN ('@FIRST@', '@SECOND@'))) FROM billing_flat_rate_contract c WHERE left(md5(c.id::text), 6) IN ('@FIRST@', '@SECOND@');
SELECT 'end reached', now();
