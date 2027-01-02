\set ON_ERROR_STOP on
BEGIN;
INSERT INTO operator_account (id, kakao_provider_key, name, status, totp_secret_encrypted)
VALUES (902, 'test:january-operator', '합성 운영자 둘', 'DISABLED', 'unused-fixture');
INSERT INTO billing_launch_paid_promotion_policy_revision
    (program_code, action, effective_at, application_starts_at, application_ends_at,
     first_payment_discount_percent, free_months_after_first_payment, eligible_plan_codes, capacity,
     first_payment_deadline_at, exclude_special_targets, public_visible, public_title, public_description,
     evidence_reference, proposed_by_operator_id)
SELECT program_code, 'REVISE', now(), now() - interval '1 minute', now() + interval '20 days',
       50, 1, ARRAY['PERSONAL', 'PRO', 'BUSINESS'], NULL, NULL, true, true, '합성 1개월 혜택', '합성 설명',
       'SYNTHETIC-ONE-MONTH', 902
FROM billing_launch_paid_promotion_policy_revision ORDER BY id LIMIT 1;
UPDATE billing_launch_paid_promotion_policy_revision SET approved_by_operator_id = 901 WHERE approved_at IS NULL;
INSERT INTO office (id, name, entity_type, registration_authority, real_estate_license_number,
                    business_registration_number, representative_name, representative_phone, address)
SELECT i, '합성 새 사무소 ' || i, 'INDIVIDUAL', '합성 관청', 'PAYING-' || i, lpad(i::text, 10, '0'), '합성 대표',
       '0200000' || lpad(i::text, 4, '0'), '합성 주소' FROM generate_series(206, 209) i;
INSERT INTO office_membership (id, office_id, user_id, role, status, request_source, approved_at)
SELECT i + 100, i, i, 'OWNER', 'APPROVED', 'REGISTRATION', now() - interval '1 hour' FROM generate_series(206, 209) i;
INSERT INTO office_registration
    (applicant_user_id, entity_type, registration_authority, real_estate_license_number,
     business_registration_number, requested_office_name, requested_representative_name,
     requested_representative_phone, requested_address, applicant_registration_relation,
     status, resulting_office_id, reviewed_at)
SELECT id, entity_type, registration_authority, real_estate_license_number, business_registration_number, name,
       representative_name, representative_phone, address, 'OWNER', 'APPROVED', id, now() - interval '1 hour'
FROM office WHERE id BETWEEN 206 AND 209;
INSERT INTO subscription (id, office_id, plan, status, pre_payment_since)
SELECT i, i, 'SOLO', 'PRE_PAYMENT', now() - interval '1 hour' FROM generate_series(206, 209) i;
INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)
SELECT i, 'OPEN', 901, '합성 개방' FROM generate_series(206, 209) i;
COMMIT;
