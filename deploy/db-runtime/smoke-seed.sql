-- Seed the eligibility inputs. Quote creation, acceptance, and V52 issuance go through HTTP.
BEGIN;

INSERT INTO public.app_user (name, email, email_verified_at, password_hash)
VALUES ('Synthetic owner', 'owner@boundary.invalid', now(), crypt('Boundary-smoke-420!', gen_salt('bf')))
RETURNING id AS user_id \gset

INSERT INTO public.office
    (name, entity_type, registration_authority, real_estate_license_number,
     business_registration_number, representative_name, representative_phone, address)
VALUES ('Synthetic office', 'INDIVIDUAL', 'Synthetic authority', 'BOUNDARY-1',
        '0000000001', 'Synthetic owner', '010-0000-0001', 'Synthetic address')
RETURNING id AS office_id \gset

INSERT INTO public.office_membership (office_id, user_id, role, status, approved_at)
VALUES (:office_id, :user_id, 'OWNER', 'APPROVED', now());

INSERT INTO public.terms_agreement (user_id, terms_code, terms_version, agreed, consent_path)
SELECT DISTINCT ON (terms_code) :user_id, terms_code, terms_version, true, 'RECONSENT'
FROM public.terms_catalog
WHERE terms_code IN ('TOS', 'PRIVACY') AND effective_at <= now()
ORDER BY terms_code, effective_at DESC, terms_version DESC;

INSERT INTO public.office_registration
    (applicant_user_id, entity_type, registration_authority, real_estate_license_number,
     business_registration_number, requested_office_name, requested_representative_name,
     requested_representative_phone, requested_address, applicant_registration_relation,
     status, resulting_office_id, reviewed_at)
SELECT :user_id, entity_type, registration_authority, real_estate_license_number,
       business_registration_number, name, representative_name, representative_phone,
       address, 'OWNER', 'APPROVED', id, now() - interval '1 minute'
FROM public.office WHERE id = :office_id;

INSERT INTO public.operator_account (kakao_provider_key, name, status, totp_secret_encrypted)
VALUES ('test:boundary-proposer', 'Synthetic proposer', 'DISABLED', 'unused-fixture')
RETURNING id AS proposer_id \gset
INSERT INTO public.operator_account (kakao_provider_key, name, status, totp_secret_encrypted)
VALUES ('test:boundary-reviewer', 'Synthetic reviewer', 'DISABLED', 'unused-fixture')
RETURNING id AS reviewer_id \gset

ALTER TABLE public.billing_launch_promotion_policy_revision
    DISABLE TRIGGER billing_guard_launch_promotion_policy_revision;
-- V61 pauses the general window at migration time. This fixture exercises the V52 issuance path,
-- so remove that directive row from the disposable database before seeding an active window.
DELETE FROM public.billing_launch_promotion_policy_revision
WHERE evidence_reference = 'REPRESENTATIVE_DIRECTIVE_20261206';
INSERT INTO public.billing_launch_promotion_policy_revision
    (action, effective_at, joined_from, joined_through, free_months, evidence_reference,
     proposed_by_operator_id, proposed_at, approved_by_operator_id, approved_at)
VALUES ('SCHEDULE', now() - interval '90 seconds',
        (now() AT TIME ZONE 'Asia/Seoul')::date - 1, (now() AT TIME ZONE 'Asia/Seoul')::date + 30,
        3, 'SYNTHETIC_SMOKE_POLICY', :proposer_id, now() - interval '100 seconds',
        :reviewer_id, now() - interval '90 seconds')
RETURNING id AS policy_id \gset
ALTER TABLE public.billing_launch_promotion_policy_revision
    ENABLE TRIGGER billing_guard_launch_promotion_policy_revision;

INSERT INTO public.billing_launch_promotion_enrollment
    (office_id, registration_authority, real_estate_license_number, policy_version,
     offer, reason, status, joined_at, policy_revision_id, free_months)
SELECT resulting_office_id, registration_authority, real_estate_license_number,
       'DEC_2026_V1', 'GENERAL', 'GENERAL_JOIN_WINDOW', 'PENDING', reviewed_at, :policy_id, 3
FROM public.office_registration WHERE resulting_office_id = :office_id;

UPDATE public.billing_launch_promotion_enrollment
SET status = 'ACTIVATED', service_available_at = joined_at, starts_at = joined_at,
    ends_at = joined_at + interval '3 months', activated_at = joined_at
WHERE office_id = :office_id;

INSERT INTO public.subscription (office_id, plan, status, pre_payment_since)
VALUES (:office_id, 'SOLO', 'PRE_PAYMENT', now());

INSERT INTO public.billing_flat_rate_price_version
    (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included, vat_rate_bp,
     terms_code, terms_version, terms_content_hash, effective_at, approval_reference)
SELECT 'PERSONAL', 1, 1, 39000, true, 1000, terms_code, terms_version, content_hash,
       effective_at, 'synthetic-fixture'
FROM public.terms_catalog
WHERE terms_code = 'SUBSCRIPTION_PURCHASE' AND effective_at <= now()
ORDER BY effective_at DESC, terms_version DESC LIMIT 1;

INSERT INTO public.promotion_campaign
    (name, code, application_starts_at, application_ends_at, free_months, status,
     created_by_operator_id, activated_by_operator_id, self_redeemable)
VALUES ('Synthetic launch benefit', 'LAUNCH_DEC_2026_GENERAL', now() - interval '2 days',
        now() - interval '1 day', 3, 'ACTIVE', :proposer_id, :reviewer_id, false);

INSERT INTO public.platform_announcement
    (title, content, audience_type, starts_at, importance, status, scheduled_at,
     created_by_operator_id, reviewed_by_operator_id)
VALUES ('boundary scheduler announcement', 'Synthetic scheduled announcement', 'ALL',
        now() - interval '1 minute', 'NORMAL', 'SCHEDULED', now() - interval '1 minute',
        :proposer_id, :reviewer_id);

COMMIT;
