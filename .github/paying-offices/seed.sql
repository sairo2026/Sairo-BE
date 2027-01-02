\set ON_ERROR_STOP on
BEGIN;
INSERT INTO app_user (id, name, email, email_verified_at, password_hash, phone, phone_verified_at)
SELECT i, '합성 이용자 ' || i, 'paying' || i || '@boundary.invalid', now() - interval '5 days',
       crypt('Boundary-smoke-420!', gen_salt('bf')), '0103000' || lpad(i::text, 4, '0'), now() - interval '5 days'
FROM generate_series(201, 215) i;
INSERT INTO office (id, name, entity_type, registration_authority, real_estate_license_number,
                    business_registration_number, representative_name, representative_phone, address)
SELECT i, '합성 결제 사무소 ' || i, 'INDIVIDUAL', '합성 관청', 'PAYING-' || i, lpad(i::text, 10, '0'), '합성 대표',
       '0200000' || lpad(i::text, 4, '0'), '합성 주소' FROM generate_series(201, 202) i;
INSERT INTO office_membership (id, office_id, user_id, role, status, request_source, approved_at) VALUES
    (201, 201, 201, 'OWNER', 'APPROVED', 'REGISTRATION', now() - interval '4 days'),
    (202, 202, 202, 'OWNER', 'APPROVED', 'REGISTRATION', now() - interval '4 days');
INSERT INTO office_membership (id, office_id, user_id, role, status, approved_at)
VALUES (203, 202, 203, 'AGENT', 'APPROVED', now() - interval '3 days');
INSERT INTO office_registration
    (applicant_user_id, entity_type, registration_authority, real_estate_license_number,
     business_registration_number, requested_office_name, requested_representative_name,
     requested_representative_phone, requested_address, applicant_registration_relation,
     status, resulting_office_id, reviewed_at)
SELECT id, entity_type, registration_authority, real_estate_license_number, business_registration_number, name,
       representative_name, representative_phone, address, 'OWNER', 'APPROVED', id, now() - interval '4 days'
FROM office WHERE id IN (201, 202);
INSERT INTO terms_agreement (user_id, terms_code, terms_version, agreed, consent_path)
SELECT u.id, t.terms_code, t.terms_version, true, 'SIGNUP_EMAIL'
FROM app_user u CROSS JOIN (
    SELECT DISTINCT ON (terms_code) terms_code, terms_version FROM terms_catalog
    WHERE terms_code IN ('TOS', 'PRIVACY') AND effective_at <= now()
    ORDER BY terms_code, effective_at DESC, terms_version DESC) t
WHERE u.id BETWEEN 201 AND 215;
INSERT INTO subscription (id, office_id, plan, status, pre_payment_since)
SELECT i, i, 'SOLO', 'PRE_PAYMENT', now() - interval '3 days' FROM generate_series(201, 202) i;
INSERT INTO operator_account (id, kakao_provider_key, name, status, totp_secret_encrypted)
VALUES (901, 'test:paying-operator', '합성 운영자', 'DISABLED', 'unused-fixture');
INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)
SELECT i, 'OPEN', 901, '합성 개방' FROM generate_series(201, 202) i;
INSERT INTO billing_flat_rate_price_version
    (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included, vat_rate_bp,
     terms_code, terms_version, terms_content_hash, effective_at, approval_reference)
SELECT p.code, 1, p.member_limit, p.monthly_amount_won, true, 1000, t.terms_code, t.terms_version, t.content_hash,
       t.effective_at, 'synthetic-fixture'
FROM billing_seat_plan p CROSS JOIN (
    SELECT * FROM terms_catalog WHERE terms_code = 'SUBSCRIPTION_PURCHASE' AND effective_at <= now()
    ORDER BY effective_at DESC, terms_version DESC LIMIT 1) t
WHERE p.code IN ('PERSONAL', 'PRO', 'BUSINESS');
ALTER TABLE billing_launch_paid_promotion_policy_revision
    DISABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision;
INSERT INTO billing_launch_paid_promotion_policy_revision
    (program_code, action, effective_at, application_starts_at, application_ends_at,
     first_payment_discount_percent, free_months_after_first_payment, eligible_plan_codes, capacity,
     first_payment_deadline_at, exclude_special_targets, public_visible, public_title, public_description,
     evidence_reference, proposed_at, approved_at)
SELECT program_code, 'SCHEDULE', now() - interval '1 minute', now() - interval '20 days', now() + interval '20 days',
       50, 3, ARRAY['PERSONAL', 'PRO', 'BUSINESS'], NULL, NULL, true, true, '합성 혜택', '합성 설명',
       evidence_reference, now(), now()
FROM billing_launch_paid_promotion_policy_revision ORDER BY id LIMIT 1;
ALTER TABLE billing_launch_paid_promotion_policy_revision
    ENABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision;
COMMIT;
