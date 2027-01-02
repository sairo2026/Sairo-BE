\set ON_ERROR_STOP on
BEGIN;
SET LOCAL session_replication_role = replica;
CREATE TEMP TABLE payer ON COMMIT DROP AS
SELECT i AS id, CASE WHEN i < 220 THEN now() - interval '1 minute' ELSE now() + interval '20 days' END AS due
FROM (SELECT generate_series(201, 212) UNION ALL VALUES (221), (222), (223), (231)) v(i);
INSERT INTO app_user (id, name, email, email_verified_at, password_hash, phone, phone_verified_at)
SELECT id, '합성 결제자 ' || id, 'payer' || id || '@boundary.invalid', now() - interval '60 days', 'unused-fixture',
       '0102000' || lpad(id::text, 4, '0'), now() - interval '60 days' FROM payer;
INSERT INTO office (id, name, entity_type, registration_authority, real_estate_license_number,
                    business_registration_number, representative_name, representative_phone, address)
SELECT id, '합성 결제 사무소 ' || id, 'INDIVIDUAL', '합성 관청', 'PAY-' || id, lpad(id::text, 10, '0'), '합성 대표',
       '0200000' || lpad(id::text, 4, '0'), '합성 주소' FROM payer;
INSERT INTO office_membership (id, office_id, user_id, role, status, request_source, approved_at)
SELECT id, id, id, 'OWNER', 'APPROVED', 'REGISTRATION', now() - interval '60 days' FROM payer;
INSERT INTO subscription (id, office_id, plan, status, current_period_start, current_period_end, cycle_anchor_at)
SELECT id, id, 'SOLO', 'ACTIVE', ((due AT TIME ZONE 'Asia/Seoul') - interval '1 month') AT TIME ZONE 'Asia/Seoul', due, ((due AT TIME ZONE 'Asia/Seoul') - interval '1 month') AT TIME ZONE 'Asia/Seoul' FROM payer;
CREATE TEMP TABLE purchase_terms ON COMMIT DROP AS
SELECT terms_code, terms_version FROM terms_catalog
WHERE terms_code = 'SUBSCRIPTION_PURCHASE' AND effective_at <= now()
ORDER BY effective_at DESC, terms_version DESC LIMIT 1;
INSERT INTO terms_agreement (id, user_id, terms_code, terms_version, agreed, consent_path, office_id, recorded_at)
SELECT 2000 + p.id, p.id, t.terms_code, t.terms_version, true, 'PURCHASE_CONSENT', p.id, now() - interval '20 days'
FROM payer p CROSS JOIN purchase_terms t;
INSERT INTO subscription_purchase_consent
    (id, subscription_id, user_id, terms_agreement_id, plan, member_count, total_amount_incl_vat, vat_amount,
     amount_limit, period_start, period_end, next_charge_at, agreed, recorded_at)
SELECT id, id, id, 2000 + id, 'SOLO', 1, 39900, 3627, 100000, ((due AT TIME ZONE 'Asia/Seoul') - interval '1 month') AT TIME ZONE 'Asia/Seoul', due, due, true,
       now() - interval '20 days' FROM payer;
INSERT INTO billing_customer
    (office_id, toss_customer_key, customer_key_issued_at, customer_key_expires_at, billing_key_encrypted,
     billing_key_registered_at, card_issuer, card_last4, billing_key_pg_environment, billing_key_pg_merchant_id,
     billing_key_pg_credential_ref)
SELECT id, 'synthetic-payer-' || id, now() - interval '20 days', now() + interval '1 year', :'billing_key',
       now() - interval '20 days', '합성카드', '12*4', 'TEST', 'sairo-stub', 'sairo-stub-credential' FROM payer;
COMMIT;
