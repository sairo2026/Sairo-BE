\set ON_ERROR_STOP on
BEGIN;
INSERT INTO property (id, office_id, category_id, name, address, occupancy_status, managing_membership_id, registration_stage)
SELECT 9000 + o, o, (SELECT id FROM property_category WHERE office_id IS NULL AND code = 'APARTMENT'),
       '합성 매물 ' || o, '합성 주소', 'VACANT', o + 100, 'ACTIVE' FROM generate_series(207, 208) o;
INSERT INTO contract (id, office_id, property_id, deal_type, managing_membership_id, contract_status,
                      seller_landlord_name, buyer_tenant_name, signed_date, balance_due_date,
                      lease_start_date, lease_end_date, deposit_amount)
SELECT 9000 + o, o, 9000 + o, 'JEONSE', o + 100, 'SIGNED', '합성 임대인', '합성 임차인', ended - 700, ended - 690,
       ended - 690, ended, 1000
FROM (SELECT office_id AS o, (free_period_ends_at AT TIME ZONE 'Asia/Seoul')::date
             + CASE office_id WHEN 207 THEN 55 ELSE 6 END AS ended
      FROM billing_launch_paid_promotion_benefit WHERE office_id IN (207, 208)) leases;
COMMIT;
