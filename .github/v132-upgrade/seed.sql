\set ON_ERROR_STOP on
BEGIN;
SET LOCAL session_replication_role = replica;

INSERT INTO app_user (id, name, email, email_verified_at, password_hash, phone, phone_verified_at)
SELECT i, '합성 사용자 ' || i, CASE WHEN i = 1 THEN 'owner@boundary.invalid' ELSE 'user' || i || '@boundary.invalid' END,
       now() - interval '60 days', crypt('Boundary-smoke-420!', gen_salt('bf')),
       '0101000' || lpad(i::text, 4, '0'), now() - interval '60 days'
FROM generate_series(1, 12) i;
INSERT INTO app_user (id, name, kakao_provider_key, kakao_unlinked_at) VALUES
    (13, '카카오만', 'synthetic-13', NULL), (14, '카카오 해제', 'synthetic-14', now() - interval '5 days');
INSERT INTO app_user (id, name, kakao_provider_key, account_status, withdrawn_at)
VALUES (15, '탈퇴', 'synthetic-15', 'WITHDRAWN', now() - interval '3 days');

INSERT INTO office (id, name, entity_type, registration_authority, real_estate_license_number,
                    business_registration_number, representative_name, representative_phone, address,
                    expiry_notice_lead_days)
SELECT i, '합성 사무소 ' || i, CASE WHEN i % 2 = 0 THEN 'CORPORATION' ELSE 'INDIVIDUAL' END, '합성 관청',
       'UPGRADE-' || i, lpad(i::text, 10, '0'), '합성 대표 ' || i, '0200000' || lpad(i::text, 4, '0'),
       '합성 주소 ' || i, CASE WHEN i = 1 THEN ARRAY[30, 7]::smallint[] END
FROM generate_series(1, 8) i;
INSERT INTO office (id, name, entity_type, internal_test_id)
VALUES (9, '합성 내부 시험', 'INDIVIDUAL', gen_random_uuid());
UPDATE office SET closed_at = now() - interval '1 day' WHERE id = 8;

INSERT INTO office_membership (id, office_id, user_id, role, status, request_source, approved_at)
SELECT i, i, i, 'OWNER', 'APPROVED', 'REGISTRATION', now() - interval '60 days' FROM generate_series(1, 8) i;
INSERT INTO office_membership (id, office_id, user_id, role, status, approved_at, revoked_at, revoked_by_type) VALUES
    (11, 1, 11, 'AGENT', 'APPROVED', now() - interval '50 days', NULL, NULL),
    (12, 1, 12, 'DEPUTY', 'APPROVED', now() - interval '40 days', NULL, NULL),
    (13, 1, 13, 'AGENT', 'REVOKED', now() - interval '40 days', now() - interval '2 days', 'OWNER'),
    (14, 1, 14, 'AGENT', 'PENDING', NULL, NULL, NULL);

INSERT INTO operator_account (id, kakao_provider_key, name, status, totp_secret_encrypted) VALUES
    (901, 'test:upgrade-proposer', '합성 제안자', 'DISABLED', 'unused-fixture'),
    (902, 'test:upgrade-reviewer', '합성 검토자', 'DISABLED', 'unused-fixture');

INSERT INTO office_registration
    (applicant_user_id, entity_type, registration_authority, real_estate_license_number,
     business_registration_number, requested_office_name, requested_representative_name,
     requested_representative_phone, requested_address, applicant_registration_relation,
     status, resulting_office_id, reviewed_at)
SELECT id, entity_type, registration_authority, real_estate_license_number, business_registration_number, name,
       representative_name, representative_phone, address, 'OWNER', 'APPROVED', id, now() - interval '59 days'
FROM office WHERE id <= 8;

INSERT INTO terms_agreement (user_id, terms_code, terms_version, agreed, consent_path, recorded_at)
SELECT u.id, t.terms_code, t.terms_version, true, 'SIGNUP_EMAIL', now() - interval '1 day'
FROM app_user u CROSS JOIN (
    SELECT DISTINCT ON (terms_code) terms_code, terms_version FROM terms_catalog
    WHERE terms_code IN ('TOS', 'PRIVACY') AND effective_at <= now()
    ORDER BY terms_code, effective_at DESC, terms_version DESC) t
WHERE u.id <= 14;

INSERT INTO promotion_campaign
    (id, name, code, application_starts_at, application_ends_at, free_months, status,
     created_by_operator_id, activated_by_operator_id)
VALUES (1, '합성 무료 혜택', 'UPGRADE_TRIAL', now() - interval '40 days', now() + interval '40 days', 3, 'ACTIVE', 901, 902);

INSERT INTO subscription (id, office_id, plan, status, trial_started_at, trial_ends_at, current_period_start,
                          current_period_end, cycle_anchor_at, past_due_since, ended_at, pre_payment_since,
                          promotion_campaign_id)
VALUES
    (1, 1, 'TEAM', 'ACTIVE', NULL, NULL, now() - interval '5 days', now() + interval '25 days', now() - interval '5 days', NULL, NULL, NULL, NULL),
    (2, 2, 'SOLO', 'ACTIVE', NULL, NULL, now() - interval '10 days', now() + interval '20 days', now() - interval '10 days', NULL, NULL, NULL, NULL),
    (3, 3, 'SOLO', 'ENDED', NULL, NULL, now() - interval '12 days', now() + interval '18 days', now() - interval '12 days', NULL, now() - interval '2 days', NULL, NULL),
    (4, 4, 'SOLO', 'TRIAL', now() - interval '15 days', now() + interval '75 days', NULL, NULL, NULL, NULL, NULL, NULL, 1),
    (5, 5, 'SOLO', 'PRE_PAYMENT', NULL, NULL, NULL, NULL, NULL, NULL, NULL, now() - interval '3 days', NULL),
    (6, 6, 'SOLO', 'ACTIVE', NULL, NULL, now() - interval '8 days', now() + interval '22 days', now() - interval '8 days', NULL, NULL, NULL, NULL),
    (7, 7, 'SOLO', 'PAST_DUE_GRACE', NULL, NULL, now() - interval '31 days', now() - interval '1 day', now() - interval '31 days', now() - interval '1 day', NULL, NULL, NULL);

CREATE TEMP TABLE purchase_terms ON COMMIT DROP AS
SELECT terms_code, terms_version, content_hash, effective_at FROM terms_catalog
WHERE terms_code = 'SUBSCRIPTION_PURCHASE' AND effective_at <= now()
ORDER BY effective_at DESC, terms_version DESC LIMIT 1;

INSERT INTO billing_flat_rate_price_version
    (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included, vat_rate_bp,
     terms_code, terms_version, terms_content_hash, effective_at, approval_reference)
SELECT 'PERSONAL', 9, 1, 39000, true, 1000, terms_code, terms_version, content_hash, effective_at, 'synthetic-fixture'
FROM purchase_terms;

CREATE TEMP TABLE paying ON COMMIT DROP AS
SELECT office, launch, paid_at, charged, status, ('00000000-0000-4000-8000-0000000000' || lpad(office::text, 2, '0'))::uuid AS quote,
       ('00000000-0000-4000-8000-0000000001' || lpad(office::text, 2, '0'))::uuid AS contract,
       ('00000000-0000-4000-8000-0000000002' || lpad(office::text, 2, '0'))::uuid AS consent
FROM (VALUES
    (2, true, now() - interval '10 days', 19500, 'PAID'),
    (3, true, now() - interval '12 days', 19500, 'FULLY_REFUNDED'),
    (6, false, now() - interval '8 days', 39000, 'PAID'),
    (7, false, now() - interval '31 days', 39000, 'PAID')) v(office, launch, paid_at, charged, status);

INSERT INTO billing_flat_rate_quote
    (id, office_id, quoted_by_membership_id, plan_code, price_revision, occupied_seats, total_amount_won,
     vat_amount_won, quoted_at, expires_at, accepted_at)
SELECT quote, office, office, 'PERSONAL', 9, 1, 39000, 3545, paid_at - interval '30 minutes',
       paid_at + interval '1 day', paid_at - interval '20 minutes' FROM paying;

INSERT INTO billing_flat_rate_contract
    (id, office_id, kind, quote_id, confirmed_by_membership_id, confirmed_by_user_id, plan_code, price_revision,
     member_limit, occupied_seats, monthly_amount_won, vat_amount_won, vat_rate_bp, terms_code, terms_version,
     terms_content_hash, statement_version, statement_text, statement_hash, confirmed_at, status,
     promotion_policy_revision_id, promotion_discount_percent, promotion_first_amount_won,
     promotion_first_vat_amount_won, promotion_free_months, promotion_first_payment_deadline_at,
     refund_terms_ack_code, refund_terms_acknowledged_at, primary_ack_code, primary_acknowledged_at)
SELECT p.contract, p.office, CASE WHEN p.launch THEN 'LAUNCH_PAID_PROMOTION' ELSE 'GENERAL_FIRST_PAID' END, p.quote,
       p.office, p.office, 'PERSONAL', 9, 1, 1, 39000, 3545, 1000, t.terms_code, t.terms_version, t.content_hash,
       CASE WHEN p.launch THEN 'LAUNCH_PAID_PROMOTION_CONTRACT_V2' ELSE 'FLAT_RATE_CONTRACT_V1' END,
       '합성 계약 문구', encode(sha256(convert_to('합성 계약 문구', 'UTF8')), 'hex'), p.paid_at - interval '15 minutes',
       CASE WHEN p.launch THEN 'AWAITING_PROMOTION_FIRST_PAYMENT' ELSE 'AWAITING_PAID_ELIGIBILITY_APPROVAL' END,
       CASE WHEN p.launch THEN (SELECT min(id) FROM billing_launch_paid_promotion_policy_revision) END,
       CASE WHEN p.launch THEN 50 END, CASE WHEN p.launch THEN 19500 END, CASE WHEN p.launch THEN 1773 END,
       CASE WHEN p.launch THEN 3 END, CASE WHEN p.launch THEN p.paid_at + interval '10 days' END,
       CASE WHEN p.launch THEN 'CHECK_REFUND_TERMS_V2' END, CASE WHEN p.launch THEN p.paid_at - interval '15 minutes' END,
       CASE WHEN p.launch THEN 'CHECK_FIRST_PAYMENT_V2' END, CASE WHEN p.launch THEN p.paid_at - interval '15 minutes' END
FROM paying p CROSS JOIN purchase_terms t;

INSERT INTO billing_launch_paid_promotion_claim
    (contract_id, office_id, program_code, registration_authority, real_estate_license_number, claimed_at)
SELECT p.contract, p.office, r.program_code, o.registration_authority, o.real_estate_license_number,
       p.paid_at - interval '15 minutes'
FROM paying p JOIN office o ON o.id = p.office
CROSS JOIN (SELECT program_code FROM billing_launch_paid_promotion_policy_revision ORDER BY id LIMIT 1) r
WHERE p.launch;

INSERT INTO terms_agreement (id, user_id, terms_code, terms_version, agreed, consent_path, office_id, recorded_at)
SELECT 1000 + p.office, p.office, t.terms_code, t.terms_version, true, 'PURCHASE_CONSENT', p.office,
       p.paid_at - interval '5 minutes'
FROM paying p CROSS JOIN purchase_terms t;
INSERT INTO subscription_purchase_consent
    (id, subscription_id, user_id, terms_agreement_id, plan, member_count, total_amount_incl_vat, vat_amount,
     amount_limit, period_start, period_end, next_charge_at, agreed, recorded_at)
SELECT office, office, office, 1000 + office, 'SOLO', 1, charged, charged / 11, charged, paid_at - interval '5 minutes',
       paid_at - interval '5 minutes' + interval '1 month', paid_at + interval '1 month', true, paid_at - interval '5 minutes'
FROM paying;
INSERT INTO billing_flat_rate_paid_consent
    (id, contract_id, office_id, subscription_id, consented_by_membership_id, consented_by_user_id,
     terms_agreement_id, purchase_consent_id, billing_key_environment, statement_version, statement_text,
     statement_hash, charge_not_before, recorded_at, refund_terms_ack_code, refund_terms_acknowledged_at,
     primary_ack_code, primary_acknowledged_at)
SELECT consent, contract, office, office, office, office, 1000 + office, office, 'TEST',
       CASE WHEN launch THEN 'LAUNCH_PAID_PROMOTION_CONSENT_V2' ELSE 'FLAT_RATE_PAID_CONVERSION_V1' END, '합성 동의 문구',
       encode(sha256(convert_to('합성 동의 문구', 'UTF8')), 'hex'), paid_at - interval '10 minutes', paid_at - interval '5 minutes',
       CASE WHEN launch THEN 'CHECK_REFUND_TERMS_V2' END, CASE WHEN launch THEN paid_at - interval '5 minutes' END,
       CASE WHEN launch THEN 'CHECK_FIRST_PAYMENT_V2' END, CASE WHEN launch THEN paid_at - interval '5 minutes' END
FROM paying;

INSERT INTO billing_customer
    (office_id, toss_customer_key, customer_key_issued_at, customer_key_expires_at, billing_key_encrypted,
     billing_key_registered_at, card_issuer, card_last4, billing_key_pg_environment, billing_key_pg_credential_ref)
SELECT office, 'synthetic-customer-' || office, paid_at - interval '1 hour', paid_at + interval '1 year',
       'synthetic-key', paid_at - interval '1 hour', '합성카드', '12*4', 'TEST', 'synthetic' FROM paying;

INSERT INTO billing_invoice
    (id, office_id, invoice_kind, subscription_id, billing_period_start, billing_period_end, amount,
     member_count_snapshot, unit_price_snapshot, vat_included_amount, price_version, consent_version,
     consent_amount_limit, consented_at, purchase_consent_id, status, due_at, paid_at, supply_amount, vat_amount,
     vat_rate_bp_snapshot, created_at)
SELECT p.office, p.office, 'SUBSCRIPTION', p.office, p.paid_at - interval '2 minutes',
       p.paid_at - interval '2 minutes' + interval '1 month', p.charged, 1, 39000, p.charged, 'PERSONAL-9',
       t.terms_version, p.charged, p.paid_at - interval '5 minutes', p.office, p.status, p.paid_at - interval '2 minutes',
       p.paid_at, p.charged - p.charged / 11, p.charged / 11, 1000, p.paid_at - interval '2 minutes'
FROM paying p CROSS JOIN purchase_terms t;
INSERT INTO billing_invoice
    (id, office_id, invoice_kind, subscription_id, billing_period_start, billing_period_end, amount,
     member_count_snapshot, unit_price_snapshot, vat_included_amount, price_version, consent_version,
     consent_amount_limit, consented_at, purchase_consent_id, status, due_at, next_retry_at, created_at)
SELECT 70, 7, 'SUBSCRIPTION', 7, now() - interval '1 day', now() + interval '30 days', 39000, 1, 39000, 39000,
       'PERSONAL-9', terms_version, 39000, now() - interval '31 days', 7, 'FAILED', now() - interval '1 day',
       now() + interval '2 days', now() - interval '1 day' FROM purchase_terms;

INSERT INTO billing_charge_attempt
    (invoice_id, attempt_no, attempted_at, result, failure_reason, failure_category, pg_transaction_id, pg_order_id,
     idempotency_key, pg_response, resolved_at, pg_environment, pg_credential_ref)
SELECT office, 1, paid_at - interval '10 seconds', 'SUCCESS', NULL, NULL, 'synthetic-tx-' || office,
       'upgrade-order-' || office, '00000000-0000-4000-8000-0000000003' || lpad(office::text, 2, '0'),
       '{"status": "DONE"}'::jsonb, paid_at, 'TEST', 'synthetic' FROM paying
UNION ALL
SELECT 70, 1, now() - interval '1 day', 'FAILED', '합성 한도 초과', 'INSUFFICIENT_FUNDS', NULL, 'upgrade-order-70',
       '00000000-0000-4000-8000-000000000370', '{"code": "REJECT"}'::jsonb, now() - interval '1 day', 'TEST', 'synthetic';

INSERT INTO billing_launch_paid_promotion_benefit
    (contract_id, office_id, subscription_id, first_invoice_id, normal_monthly_amount_won, first_payment_amount_won,
     discount_amount_won, free_months, free_benefit_amount_won, paid_period_starts_at, paid_period_ends_at,
     free_period_ends_at, recorded_at)
SELECT p.contract, p.office, p.office, p.office, 39000, 19500, 19500, 3, 117000, i.billing_period_start,
       i.billing_period_end, i.billing_period_start + interval '4 months', p.paid_at
FROM paying p JOIN billing_invoice i ON i.id = p.office WHERE p.launch;

INSERT INTO refund_request
    (id, office_id, invoice_id, reason_code, reason_event_type, requested_at, status, reviewed_by_operator_id,
     reviewed_at, refund_amount, entitlement_amount, pg_idempotency_key, pg_refund_id, resolved_at,
     original_approved_amount)
VALUES (1, 3, 3, 'FIRST_PAYMENT_FULL_REFUND', 'USER_REQUEST', now() - interval '3 days', 'COMPLETED', 901,
        now() - interval '2 days', 19500, 19500, '00000000-0000-4000-8000-000000000401', 'synthetic-refund',
        now() - interval '2 days', 19500);
INSERT INTO billing_launch_paid_promotion_refund_closure
    (contract_id, office_id, subscription_id, first_invoice_id, refund_request_id, reason_code, basis, closed_at)
SELECT contract, 3, 3, 3, 1, 'REFUND_FULL_FIRST_PAYMENT', 'OWNER_REFUND_REQUEST', now() - interval '2 days'
FROM paying WHERE office = 3;
INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at, cancelled_by_membership_id)
VALUES (6, now() - interval '1 day', now() + interval '22 days', 6);

SET LOCAL session_replication_role = origin;

INSERT INTO property_category (id, office_id, code, name)
SELECT 1000 + i, i, 'UPGRADE', '합성 분류 ' || i FROM generate_series(1, 8) i;

INSERT INTO customer
    (id, office_id, is_corporation, name, managing_membership_id, phone, secondary_phone, email, memo, data_source,
     data_purpose, retention_until, deleted_at, created_at, updated_at, processing_basis)
SELECT i, 1, i % 50 = 0, '합성 고객 ' || i, CASE WHEN i % 3 = 0 THEN 11 ELSE 1 END,
       CASE WHEN i % 5 <> 0 THEN '010' || lpad((i * 7919 % 100000000)::text, 8, '0') END,
       CASE WHEN i % 11 = 0 THEN '02' || lpad((i * 104729 % 100000000)::text, 8, '0') END,
       CASE WHEN i % 4 = 0 THEN 'c' || i || '@boundary.invalid' END, CASE WHEN i % 6 = 0 THEN repeat('합성 메모 ', 40) END,
       '합성', '합성 시험', current_date + 365, CASE WHEN i % 20 = 0 THEN now() - interval '1 day' END,
       now() - i * interval '7 minutes', now() - i * interval '3 minutes',
       CASE WHEN i % 7 = 0 THEN 'CONSENT' ELSE 'UNSPECIFIED' END
FROM generate_series(1, 5000) i;
INSERT INTO customer (id, office_id, name, managing_membership_id, data_source, data_purpose, retention_until)
SELECT 5000 + o * 100 + k, o, '합성 고객 ' || o || '-' || k, o, '합성', '합성 시험', current_date + 30
FROM generate_series(2, 8) o, generate_series(1, 20) k;

INSERT INTO property
    (id, office_id, category_id, name, address, address_detail, exclusive_area_sqm, common_area_sqm, supply_area_sqm,
     land_area_sqm, gross_floor_area_sqm, move_in_date, maintenance_fee_amount, occupancy_status, description, memo,
     reference_lease_end_date, reference_lease_end_source, managing_membership_id, registration_stage, created_at,
     updated_at, deleted_at)
SELECT i, 1, CASE WHEN i % 2 = 0 THEN 1001 ELSE (SELECT min(id) FROM property_category WHERE is_system) END,
       CASE WHEN i % 500 = 0 THEN repeat('가', 100) ELSE '합성 매물 ' || i % 900 END,
       CASE WHEN i % 4 = 0 THEN NULL WHEN i % 250 = 1 THEN repeat('나', 300)
            ELSE '합성시  합성구 시험로 ' || i % 300 || ' - ' || i % 7 END,
       CASE WHEN i % 3 = 0 THEN i % 30 || '층 ' || i || '호' END,
       CASE WHEN i % 5 <> 0 THEN 20 + i % 200 END, CASE WHEN i % 10 = 0 THEN 3.25 END,
       CASE WHEN i % 5 <> 0 THEN 30 + i % 200 END, NULL, NULL, CASE WHEN i % 6 = 0 THEN current_date + i % 90 END,
       CASE WHEN i % 3 = 0 THEN 100000 END, CASE WHEN i % 3 = 0 THEN 'TENANT_OCCUPIED' ELSE 'UNKNOWN' END,
       CASE WHEN i % 8 = 0 THEN repeat('합성 설명 ', 50) END, NULL, CASE WHEN i % 9 = 0 THEN current_date + 100 END,
       CASE WHEN i % 9 = 0 THEN '합성 계약서' END, CASE WHEN i % 4 <> 0 THEN CASE WHEN i % 3 = 0 THEN 11 ELSE 1 END END,
       CASE WHEN i % 4 = 0 THEN 'DRAFT' ELSE 'ACTIVE' END, now() - i * interval '11 minutes',
       now() - (i / 3) * interval '5 minutes', CASE WHEN i % 25 = 0 THEN now() - interval '2 days' END
FROM generate_series(1, 2500) i;
INSERT INTO property (id, office_id, category_id, name)
SELECT 2500 + o * 100 + k, o, 1000 + o, '합성 매물 ' || o || '-' || k FROM generate_series(2, 8) o, generate_series(1, 10) k;

INSERT INTO customer_demand_condition
    (customer_id, deal_type, category_id, price_min, price_max, deposit_min, deposit_max, rent_min, rent_max,
     area_min, area_max, move_in_date)
SELECT i, CASE i % 3 WHEN 0 THEN 'SALE' WHEN 1 THEN 'JEONSE' ELSE 'MONTHLY' END, CASE WHEN i % 8 = 0 THEN 1001 END,
       CASE WHEN i % 3 = 0 THEN 100000000 END, CASE WHEN i % 6 = 0 THEN 900000000 END, NULL,
       CASE WHEN i % 3 = 1 THEN 300000000 END, NULL, NULL, CASE WHEN i % 5 = 0 THEN 20.5 END, NULL, NULL
FROM generate_series(4, 5000, 4) i;
INSERT INTO customer_demand_condition (customer_id, deal_type)
SELECT i, d FROM generate_series(8, 5000, 40) i, unnest(ARRAY['SALE', 'JEONSE', 'MONTHLY', 'SALE']) d;
INSERT INTO customer_demand_condition (customer_id, deal_type)
SELECT 5000 + o * 100 + 1, 'SALE' FROM generate_series(2, 8) o;
INSERT INTO customer_demand_region (demand_condition_id, region_name)
SELECT id, '합성동 ' || r FROM customer_demand_condition, generate_series(1, 3) r WHERE id % 2 = 0;

INSERT INTO customer_consultation (customer_id, occurred_at, author_membership_id, content, consultation_type)
SELECT i, now() - i * interval '1 hour', CASE WHEN i % 2 = 0 THEN 1 ELSE 11 END, '합성 상담 ' || i, 'FIRST_INQUIRY'
FROM generate_series(1, 1500) i;
INSERT INTO customer_consultation (customer_id, occurred_at, author_membership_id, content, consultation_type)
SELECT i, now() - i * interval '30 minutes', 1, repeat('합성 후속 ', 30), 'FOLLOWUP'
FROM generate_series(1, 600) i, generate_series(1, 2);
INSERT INTO customer_consultation_revision
    (consultation_id, previous_occurred_at, previous_content, previous_consultation_type, correction_reason,
     corrected_by_membership_id)
SELECT id, occurred_at, '합성 이전 내용', consultation_type, '합성 정정', 1 FROM customer_consultation WHERE id % 5 = 0;

INSERT INTO property_photo (property_id, object_key, description, sort_order)
SELECT i, CASE WHEN i % 40 = 0 THEN 'synthetic/shared.jpg' ELSE 'synthetic/' || i || '/' || k || '.jpg' END,
       NULL, CASE WHEN i % 3 = 0 THEN 0 ELSE k END
FROM generate_series(1, 900) i, generate_series(1, 4) k;
INSERT INTO property_offer (property_id, deal_type, status, sale_price, deposit_amount, monthly_rent_amount, premium_amount)
SELECT i, 'SALE', CASE WHEN i % 3 = 0 THEN 'NEGOTIATING' ELSE 'AVAILABLE' END, i * 1000000::bigint, NULL::bigint, NULL::bigint, NULL::bigint
FROM generate_series(1, 2500, 2) i
UNION ALL
SELECT i, 'MONTHLY', CASE WHEN i % 2 = 0 THEN 'COMPLETED' ELSE 'AVAILABLE' END, NULL, 10000000, 500000, NULL
FROM generate_series(1, 2500, 3) i
UNION ALL
SELECT i, 'JEONSE', 'WITHDRAWN', NULL::bigint, NULL::bigint, NULL::bigint, NULL::bigint FROM generate_series(1, 2500, 5) i, generate_series(1, 2);
INSERT INTO property_owner_occupant (office_id, property_id, customer_id, role, start_date, end_date)
SELECT 1, i, i + 1000, 'OWNER', current_date - 400, CASE WHEN i % 10 = 0 THEN current_date - 10 END
FROM generate_series(1, 1500) i
UNION ALL
SELECT 1, i, i + 2, 'OCCUPANT', current_date - 100, NULL FROM generate_series(1, 1500, 3) i;
INSERT INTO customer_property_interest (office_id, customer_id, property_id, start_date)
SELECT 1, i * 3 + 1, i, current_date - 5 FROM generate_series(1, 400) i;

UPDATE customer SET deleted_at = now() - interval '4 hours' WHERE id BETWEEN 4501 AND 4550;
INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id, executed_by_membership_id, office_id)
SELECT i - 500, i, 1, 1 FROM generate_series(4501, 4550) i;

INSERT INTO contract
    (id, office_id, property_id, deal_type, managing_membership_id, seller_landlord_name, buyer_tenant_name,
     signed_date, sale_price, deposit_amount, monthly_rent_amount, balance_due_date, balance_due_date_pending_reason,
     lease_start_date, lease_end_date, contract_status, lease_period_status, settlement_status)
SELECT i, 1, i, CASE i % 3 WHEN 0 THEN 'SALE' WHEN 1 THEN 'JEONSE' ELSE 'MONTHLY' END, 1, '합성 매도 ' || i, '합성 매수 ' || i,
       current_date - i % 300, CASE WHEN i % 3 = 0 THEN 500000000 END, CASE WHEN i % 3 <> 0 THEN 100000000 END,
       CASE WHEN i % 3 = 2 THEN 700000 END, CASE WHEN i % 4 <> 0 THEN current_date + i % 60 END,
       CASE WHEN i % 4 = 0 THEN '합성 미정' END, CASE WHEN i % 3 <> 0 THEN current_date - i % 300 END,
       CASE WHEN i % 3 <> 0 THEN current_date - i % 300 + 730 END, CASE WHEN i % 7 = 0 THEN 'ENDED' ELSE 'SIGNED' END,
       CASE WHEN i % 3 <> 0 THEN 'IN_PROGRESS' END, CASE WHEN i % 2 = 0 THEN 'PARTIAL' ELSE 'UNDECIDED' END
FROM generate_series(1, 600) i;
INSERT INTO contract (id, office_id, property_id, deal_type, managing_membership_id)
SELECT 600 + i, 1, 600 + i, 'SALE', 11 FROM generate_series(1, 60) i;
UPDATE contract SET previous_contract_id = id - 300 WHERE id BETWEEN 301 AND 340;
UPDATE contract SET duplicate_of_contract_id = id - 100, duplicate_excluded_at = now(), duplicate_exclusion_reason = '합성 중복',
       duplicate_excluded_by_membership_id = 1 WHERE id BETWEEN 501 AND 520;
INSERT INTO contract_party (contract_id, side, sequence_no, name, phone, customer_id)
SELECT i, s, 1, '합성 당사자 ' || i, NULL, CASE WHEN i % 2 = 0 THEN i END
FROM generate_series(1, 600) i, unnest(ARRAY['SELLER_LANDLORD', 'BUYER_TENANT']) s;
INSERT INTO contract_fee (contract_id, payer_type, payer_party_id, agreed_fee_amount, vat_included, supply_amount,
                          tax_amount, total_amount, billed_at, due_at)
SELECT contract_id, side, id, 1000000, false, 1000000, 100000, 1100000, current_date - 3,
       CASE WHEN contract_id % 2 = 0 THEN current_date + 10 END FROM contract_party;
INSERT INTO contract_fee_transaction (fee_id, transaction_type, amount, actual_date, recorded_by_membership_id)
SELECT id, 'RECEIPT', 500000, current_date, 1 FROM contract_fee WHERE id % 3 = 0;
INSERT INTO contract_followup_task (contract_id, task_type, report_deadline)
SELECT i, 'D90_FOLLOWUP', CASE WHEN i % 2 = 0 THEN current_date + 30 END FROM generate_series(1, 200) i;
INSERT INTO contract_payment_schedule (contract_id, installment_type, sequence_no, scheduled_date, scheduled_amount)
SELECT i, t, 1, CASE WHEN i % 5 <> 0 THEN current_date + i % 40 END, 10000000
FROM generate_series(1, 600) i, unnest(ARRAY['DEPOSIT', 'INTERIM', 'BALANCE']) t;
INSERT INTO contract_payment_transaction (schedule_id, actual_amount, actual_date, confirmed_by_membership_id)
SELECT id, scheduled_amount, current_date, 1 FROM contract_payment_schedule WHERE installment_type = 'DEPOSIT';
INSERT INTO contract_status_history (contract_id, track, from_status, to_status, changed_by_membership_id)
SELECT id, 'CONTRACT', NULL, 'DRAFT', 1 FROM contract
UNION ALL
SELECT id, 'CONTRACT', 'DRAFT', 'SIGNED', NULL FROM contract WHERE contract_status <> 'DRAFT'
UNION ALL
SELECT id, 'SETTLEMENT', NULL, 'UNDECIDED', 1 FROM contract WHERE id % 2 = 1;

INSERT INTO visit_coordination
    (id, office_id, customer_id, manager_membership_id, status, period_start_date, period_end_date, cancelled_at,
     reschedule_trigger_type, reschedule_raised_at)
SELECT i, 1, CASE WHEN i % 8 <> 0 THEN i END, CASE WHEN i % 2 = 0 THEN 1 ELSE 11 END, s.status, current_date, current_date + 14,
       CASE WHEN s.status = 'CANCELLED' THEN now() END, CASE WHEN s.status = 'RESCHEDULE_REQUIRED' THEN 'SCHEDULE_CHANGED' END,
       CASE WHEN s.status = 'RESCHEDULE_REQUIRED' THEN now() END
FROM generate_series(1, 400) i CROSS JOIN LATERAL (SELECT (ARRAY['TIME_COLLECTING', 'COORDINATABLE', 'CONFIRMED',
     'VISIT_COMPLETED', 'CANCELLED', 'RESCHEDULE_REQUIRED', 'VISIT_INCOMPLETE', 'FINAL_CONFIRMATION_REQUIRED',
     'TIME_COLLECTING'])[CASE WHEN i % 8 = 0 THEN 1 ELSE 1 + i % 9 END] AS status) s;
INSERT INTO visit_candidate_property (id, coordination_id, office_id, property_id, property_office_id, sort_order)
SELECT i, i, 1, i, 1, 1 FROM generate_series(1, 400) i;
INSERT INTO visit_schedule_item
    (coordination_id, office_id, candidate_property_id, scheduled_start_at, scheduled_end_at, sort_order, result, actual_visited_at)
SELECT i, 1, i, now() + (i - 200) * interval '2 hours', now() + (i - 200) * interval '2 hours' + interval '30 minutes', 1,
       CASE WHEN i % 4 = 0 THEN 'COMPLETED' WHEN i % 7 = 0 THEN 'CANCELLED' ELSE 'SCHEDULED' END,
       CASE WHEN i % 4 = 0 THEN now() END FROM generate_series(1, 400) i;
INSERT INTO property_access_approval
    (id, property_id, approver_type, approver_name, valid_from, valid_until, source, recorded_by_membership_id,
     confirmed_at, retention_until)
SELECT i, i, 'OWNER', '합성 승인자', now() - interval '1 day', now() + interval '60 days', 'PROXY', 1, now(), current_date + 90
FROM generate_series(1, 100) i;
INSERT INTO visit_approver_condition (id, approval_id, version_no, applies_from, applies_until, source, recorded_by_membership_id)
SELECT i, i, 1, now() - interval '1 day', now() + interval '50 days', 'PROXY', 1 FROM generate_series(1, 100) i;
INSERT INTO visit_request
    (condition_id, approval_id, property_id, applicant_office_id, applicant_membership_id, coordination_id,
     candidate_property_id, requested_start_at, requested_end_at, expected_duration_minutes, status, closed_at, property_office_id)
SELECT i, i, i, 1, 1, i, i, now() + interval '3 days', now() + interval '3 days 30 minutes', 30,
       CASE WHEN i % 3 = 0 THEN 'WITHDRAWN' ELSE 'PENDING' END, CASE WHEN i % 3 = 0 THEN now() END, 1
FROM generate_series(1, 100) i;
INSERT INTO visit_property_apply_grant (approval_id, property_id, owner_office_id, grantee_office_id, granted_by_membership_id)
SELECT i, i, 1, 2, 1 FROM generate_series(1, 30) i;
INSERT INTO visit_contact_record
    (office_id, coordination_id, property_id, record_kind, contact_party, contact_method, visit_starts_at,
     outside_approved_time, recorded_by_membership_id, recorded_at)
SELECT 1, i, CASE WHEN i % 2 = 0 THEN i END, 'WALK_IN', 'CUSTOMER', 'PHONE', now(), false, 1, now() FROM generate_series(1, 60) i;

INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time, related_customer_id, related_property_id,
                  memo, status, source_type, source_id, completed_at)
SELECT 1, '합성 업무 ' || i, CASE i % 3 WHEN 0 THEN 1 WHEN 1 THEN 11 ELSE 12 END, current_date + i % 30 - 10,
       CASE WHEN i % 4 = 0 THEN time '10:30' END, CASE WHEN i % 5 = 0 THEN i END, CASE WHEN i % 6 = 0 THEN i END, NULL,
       CASE WHEN i % 7 = 0 THEN 'DONE' WHEN i % 11 = 0 THEN 'CANCELLED' ELSE 'TODO' END, s.kind,
       CASE WHEN s.kind <> 'MANUAL' THEN 1 + i % 400 END, CASE WHEN i % 7 = 0 THEN now() END
FROM generate_series(1, 2400) i CROSS JOIN LATERAL (SELECT (ARRAY['MANUAL', 'MANUAL', 'MANUAL', 'VISIT',
     'CONTRACT_BALANCE', 'CONTRACT_MATURITY'])[1 + i % 6] AS kind) s;
INSERT INTO work_share (office_id, target_type, target_id, membership_id, shared_by_membership_id, created_at)
SELECT 1, t, i, 11, 1, now() FROM generate_series(1, 90) i, unnest(ARRAY['CUSTOMER', 'PROPERTY', 'TASK']) t;

INSERT INTO notification (office_id, recipient_user_id, notification_type, message, target_type, target_id, read_at)
SELECT 1, 1 + 10 * (i % 2), k, '합성 알림', CASE WHEN i % 2 = 0 THEN 'NONE' ELSE 'CUSTOMER' END, CASE WHEN i % 2 = 1 THEN i END,
       CASE WHEN i % 3 = 0 THEN now() END
FROM generate_series(1, 40) i, unnest(ARRAY[
    'OFFICE_REVIEW', 'MEMBERSHIP_APPROVAL_NEEDED', 'INVITATION', 'ASSIGNEE_CHANGED', 'VISIT_SCHEDULED', 'VISIT_CONFIRMED',
    'VISIT_RESCHEDULE_NEEDED', 'VISIT_COMPLETION_PENDING', 'VISIT_SUPERVISION_CHECK', 'SECURITY_ALERT', 'NOTICE',
    'TRIAL_ENDING', 'PLAN_CHANGED', 'PAYMENT', 'RETURN_SCHEDULED', 'DELETION_SCHEDULED', 'SUPPORT_REPLY', 'TERMS_CHANGED',
    'CONTRACT_EXPIRY', 'OWNER_TRANSFER', 'PRIVACY_REQUEST']) k;

INSERT INTO import_batch
    (id, office_id, uploaded_by_membership_id, source_system, target_type, file_object_key, file_name, row_count,
     succeeded_count, failed_count, skipped_duplicate_count, status, executed_at, cancellable_until, cancelled_at,
     cancelled_count, not_cancelled_items, failure_reason)
VALUES
    (1, 1, 1, '합성', 'CUSTOMER', 'synthetic/import/1.csv', '고객.csv', 300, 280, 15, 5, 'COMPLETED', now() - interval '2 hours', now() + interval '22 hours', NULL, NULL, NULL, NULL),
    (2, 1, 1, '합성', 'PROPERTY', 'synthetic/import/2.csv', '매물.csv', 200, NULL, NULL, NULL, 'EXECUTING', now(), now() + interval '24 hours', NULL, NULL, NULL, NULL),
    (3, 1, 11, '합성', 'CUSTOMER', 'synthetic/import/3.csv', '실패.csv', NULL, NULL, NULL, NULL, 'FAILED', NULL, NULL, NULL, NULL, NULL, '합성 실패'),
    (4, 1, 1, '합성', 'CUSTOMER', 'synthetic/import/4.csv', '취소.csv', 10, 10, 0, NULL, 'CANCELLED', now() - interval '3 hours', now() + interval '21 hours', now() - interval '1 hour', 9, '[1]'::jsonb, NULL),
    (5, 1, 1, '합성', 'CONTRACT', 'synthetic/import/5.csv', '계약.csv', 20, NULL, NULL, NULL, 'PREVIEW', NULL, NULL, NULL, NULL, NULL, NULL);
INSERT INTO import_mapping_version (import_batch_id, office_id, version_no, source_system, target_type, confirmed_by_type, confirmed_by_membership_id)
VALUES (1, 1, 1, '합성', 'CUSTOMER', 'MEMBERSHIP', 1), (2, 1, 1, '합성', 'PROPERTY', 'MEMBERSHIP', 1);
INSERT INTO import_row_result (batch_id, office_id, source_row_number, result, failure_reason, skip_reason)
SELECT 1, 1, i, CASE WHEN i <= 280 THEN 'SUCCEEDED' WHEN i <= 295 THEN 'FAILED' ELSE 'SKIPPED' END,
       CASE WHEN i BETWEEN 281 AND 295 THEN '합성 오류' END, CASE WHEN i > 295 THEN 'DUPLICATE_EXISTING' END
FROM generate_series(1, 300) i
UNION ALL
SELECT 2, 1, i, 'SUCCEEDED', NULL, NULL FROM generate_series(1, 80) i;
INSERT INTO import_record_link (batch_id, office_id, source_system, source_type, source_id, target_entity_type, target_entity_id)
SELECT 1, 1, '합성', 'CUSTOMER', 'c' || i, 'CUSTOMER', i FROM generate_series(1, 280) i
UNION ALL
SELECT 2, 1, '합성', 'PROPERTY', 'p' || i, 'PROPERTY', i FROM generate_series(1, 80) i;

INSERT INTO export_job (office_id, created_by_membership_id, scope, table_codes, status, file_object_key, file_expires_at,
                        failure_reason, created_at)
SELECT 1, 1, CASE WHEN i % 2 = 0 THEN 'FULL' ELSE 'TABLES' END, CASE WHEN i % 2 = 1 THEN '["CUSTOMER", "TASK"]'::jsonb END,
       s.status, CASE WHEN s.status = 'COMPLETED' AND i % 4 <> 0 THEN 'synthetic/export/' || i || '.zip' END,
       s.at + interval '24 hours', CASE WHEN s.status = 'FAILED' THEN '합성 실패' END, s.at
FROM generate_series(1, 30) i CROSS JOIN LATERAL (
    SELECT (ARRAY['COMPLETED', 'FAILED', 'PENDING'])[1 + i % 3] AS status, now() - i * interval '1 hour' AS at) s;

INSERT INTO deletion_pending_object (target_type, target_id, object_key)
SELECT 'PROPERTY_PHOTO', i, 'synthetic/pending/' || i || '.jpg' FROM generate_series(1, 20) i;

DO $$
DECLARE
    item record;
BEGIN
    FOR item IN
        SELECT a.attrelid::regclass AS relation, a.attname AS name,
               pg_get_serial_sequence(a.attrelid::regclass::text, a.attname) AS sequence
        FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid
        WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND a.attidentity <> ''
    LOOP
        EXECUTE format('SELECT setval(%L, greatest((SELECT coalesce(max(%I), 0) FROM %s), 1) + 1)',
                       item.sequence, item.name, item.relation);
    END LOOP;
END;
$$;
COMMIT;
ANALYZE;
