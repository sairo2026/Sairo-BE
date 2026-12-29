SET LOCAL lock_timeout = '3s';

ALTER TABLE public.office ADD COLUMN business_contact_phone varchar(30);

ALTER TABLE public.app_user ADD COLUMN signup_privacy_version varchar(20);

COMMENT ON COLUMN public.app_user.signup_privacy_version IS '가입한 순간 약관 목록에 게시된 개인정보처리방침 판이다. 동의가 아니라 안내 기록이며 이전 가입자는 비어 있다';

COMMENT ON COLUMN public.office.business_contact_phone IS '고객과 승인자에게 보이는 사무소 업무 연락처다. 값이 없으면 대표 연락처를 보인다';

CREATE FUNCTION office_license_key(value text) RETURNS text LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT regexp_replace(
        translate(normalize(value, NFKC),
                  U&'\2010\2011\2012\2013\2014\2015\2212\2500\FE58\FE63\FF0D',
                  '-----------'),
        '[\u0001-\u0020\u007F-\u00A0\u00AD\u0600-\u0605\u061C\u06DD\u070F\u0890\u0891\u08E2\u1680\u180E\u2000-\u200F\u2028-\u202F\u205F-\u2064\u2066-\u206F\u3000\uFEFF\uFFF9-\uFFFB\U000110BD\U000110CD\U00013430-\U0001343F\U0001BCA0-\U0001BCA3\U0001D173-\U0001D17A\U000E0001\U000E0020-\U000E007F]',
        '', 'g');
$$;

COMMENT ON FUNCTION office_license_key(text) IS '표기가 다른 개설등록번호를 같은 번호로 비교하는 값이다. 저장값은 바꾸지 않는다';

CREATE OR REPLACE FUNCTION billing_guard_launch_promotion_target() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.approved_by_operator_id IS NOT NULL OR NEW.approved_at IS NOT NULL THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch promotion target must be proposed first';
        END IF;
        NEW.proposed_at := clock_timestamp();
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.approved_at IS NOT NULL OR NEW.approved_by_operator_id IS NULL
           OR (to_jsonb(NEW) - ARRAY['approved_by_operator_id', 'approved_at'])
              <> (to_jsonb(OLD) - ARRAY['approved_by_operator_id', 'approved_at']) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'only initial target approval is allowed';
        END IF;
        PERFORM pg_advisory_xact_lock(hashtextextended(
            jsonb_build_array('launch-promotion', NEW.policy_version, NEW.registration_authority,
                              office_license_key(NEW.real_estate_license_number))::text, 0));
        NEW.approved_at := clock_timestamp();
    ELSIF OLD.approved_at IS NOT NULL THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'approved launch promotion target is immutable';
    ELSE
        RETURN OLD;
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION billing_guard_launch_promotion_enrollment() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    approved_offer text;
    approved_license text;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch promotion enrollment is durable';
    END IF;
    IF NOT EXISTS (
        SELECT FROM office_registration r WHERE r.resulting_office_id = NEW.office_id
          AND r.status = 'APPROVED' AND r.reviewed_at = NEW.joined_at
          AND r.registration_authority = NEW.registration_authority
          AND office_license_key(r.real_estate_license_number) = office_license_key(NEW.real_estate_license_number)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch promotion requires verified office identity';
    END IF;
    IF TG_OP = 'INSERT' THEN
        PERFORM pg_advisory_xact_lock(hashtextextended(
            jsonb_build_array('launch-promotion', NEW.policy_version, NEW.registration_authority,
                              office_license_key(NEW.real_estate_license_number))::text, 0));
        IF EXISTS (
            SELECT FROM billing_launch_promotion_enrollment e
             WHERE e.registration_authority = NEW.registration_authority
               AND office_license_key(e.real_estate_license_number) = office_license_key(NEW.real_estate_license_number)
               AND e.real_estate_license_number <> NEW.real_estate_license_number
               AND e.office_id <> NEW.office_id
        ) THEN
            RETURN NULL;
        END IF;
        IF NEW.status = 'ACTIVATED' THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch promotion enrollment must be recorded first';
        END IF;
        IF NEW.offer IN ('INTERVIEW', 'OUTREACH') AND NOT EXISTS (
            SELECT FROM billing_launch_promotion_target t WHERE t.policy_version = NEW.policy_version
              AND t.registration_authority = NEW.registration_authority
              AND office_license_key(t.real_estate_license_number) = office_license_key(NEW.real_estate_license_number)
              AND t.offer = NEW.offer AND t.approved_at <= clock_timestamp()
        ) THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'special launch promotion target must be approved';
        END IF;
        SELECT t.offer, t.real_estate_license_number INTO approved_offer, approved_license
          FROM billing_launch_promotion_target t
         WHERE (t.policy_version, t.registration_authority, office_license_key(t.real_estate_license_number)) =
               (NEW.policy_version, NEW.registration_authority, office_license_key(NEW.real_estate_license_number))
           AND t.approved_at IS NOT NULL
         ORDER BY t.offer = 'INTERVIEW' DESC, t.real_estate_license_number = NEW.real_estate_license_number DESC, t.real_estate_license_number
         LIMIT 1;
        IF approved_offer IS NOT NULL
           AND (NEW.offer <> 'GENERAL' OR NEW.free_months <=
                CASE WHEN approved_offer = 'INTERVIEW' THEN 6 ELSE 3 END) THEN
            NEW.offer := approved_offer;
            NEW.real_estate_license_number := approved_license;
            NEW.reason := 'APPROVED_' || approved_offer;
            NEW.status := 'PENDING';
        END IF;
        NEW.initial_offer := NEW.offer;
    ELSIF NEW.offer <> OLD.offer THEN
        IF NOT (
            ((NEW.offer = 'INTERVIEW' AND OLD.offer <> 'INTERVIEW')
              OR (NEW.offer = 'OUTREACH' AND OLD.offer IN ('NONE', 'GENERAL')))
            AND OLD.free_months <= CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END
            AND EXISTS (
                SELECT FROM billing_launch_promotion_target t
                 WHERE (t.policy_version, t.registration_authority, t.real_estate_license_number, t.offer) =
                       (OLD.policy_version, OLD.registration_authority, NEW.real_estate_license_number, NEW.offer)
                   AND t.approved_at IS NOT NULL
            )
            AND office_license_key(NEW.real_estate_license_number) = office_license_key(OLD.real_estate_license_number)
            AND (to_jsonb(NEW) - ARRAY['offer', 'reason', 'status', 'ends_at', 'target_offer',
                                       'real_estate_license_number']) =
                (to_jsonb(OLD) - ARRAY['offer', 'reason', 'status', 'ends_at', 'target_offer',
                                       'real_estate_license_number'])
            AND ((OLD.status <> 'ACTIVATED' AND NEW.status = 'PENDING' AND NEW.ends_at IS NULL)
              OR (OLD.status = 'ACTIVATED' AND NEW.status = 'ACTIVATED' AND NEW.ends_at =
                  greatest(OLD.ends_at, (((OLD.starts_at AT TIME ZONE 'Asia/Seoul') +
                      CASE WHEN NEW.offer = 'INTERVIEW' THEN interval '6 months' ELSE interval '3 months' END)
                      AT TIME ZONE 'Asia/Seoul'))))
        ) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch promotion target improvement is not valid';
        END IF;
    ELSIF OLD.status <> 'PENDING' OR NEW.status <> 'ACTIVATED'
          OR (OLD.verified_legacy_ends_at IS NOT NULL AND (NEW.verified_legacy_ends_at IS NULL
              OR NEW.verified_legacy_ends_at < OLD.verified_legacy_ends_at))
          OR ROW(NEW.office_id, NEW.registration_authority, NEW.real_estate_license_number,
                 NEW.policy_version, NEW.offer, NEW.initial_offer, NEW.reason, NEW.joined_at, NEW.recorded_at)
             IS DISTINCT FROM ROW(OLD.office_id, OLD.registration_authority, OLD.real_estate_license_number,
                                  OLD.policy_version, OLD.offer, OLD.initial_offer, OLD.reason, OLD.joined_at, OLD.recorded_at) THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'only initial launch promotion activation is allowed';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION billing_apply_approved_launch_promotion_target() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE billing_launch_promotion_enrollment e
       SET offer = NEW.offer,
           real_estate_license_number = NEW.real_estate_license_number,
           reason = 'APPROVED_' || NEW.offer,
           status = CASE WHEN e.status = 'ACTIVATED' THEN 'ACTIVATED' ELSE 'PENDING' END,
           ends_at = CASE WHEN e.status = 'ACTIVATED' THEN
               greatest(e.ends_at, (((e.starts_at AT TIME ZONE 'Asia/Seoul') +
                   CASE WHEN NEW.offer = 'INTERVIEW' THEN interval '6 months' ELSE interval '3 months' END)
                   AT TIME ZONE 'Asia/Seoul')) END
     WHERE (e.policy_version, e.registration_authority, office_license_key(e.real_estate_license_number)) =
           (NEW.policy_version, NEW.registration_authority, office_license_key(NEW.real_estate_license_number))
       AND e.free_months <= CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END
       AND ((NEW.offer = 'INTERVIEW' AND e.offer <> 'INTERVIEW')
         OR (NEW.offer = 'OUTREACH' AND e.offer IN ('NONE', 'GENERAL')));
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION billing_guard_launch_trial_entitlement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch trial entitlement is immutable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    IF EXISTS (
        SELECT FROM billing_invoice i
         WHERE i.invoice_kind = 'SUBSCRIPTION'
           AND (i.office_id = NEW.office_id OR i.subscription_id = NEW.subscription_id)
    ) OR NOT EXISTS (
        SELECT FROM billing_launch_promotion_enrollment e
          JOIN billing_flat_rate_quote q ON q.id = NEW.quote_id AND q.office_id = e.office_id
          JOIN billing_flat_rate_price_version p ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
          JOIN billing_office_seat_term t ON t.office_id = e.office_id AND t.revision = NEW.seat_revision
          JOIN promotion_grant g ON g.id = NEW.grant_id AND g.office_id = e.office_id
          JOIN promotion_campaign c ON c.id = g.campaign_id
          JOIN subscription s ON s.id = g.subscription_id AND s.office_id = e.office_id
          JOIN office o ON o.id = e.office_id
          JOIN office_registration r ON r.resulting_office_id = e.office_id
          JOIN office_membership m ON m.id = q.quoted_by_membership_id AND m.office_id = e.office_id
          JOIN app_user u ON u.id = m.user_id
         WHERE e.office_id = NEW.office_id AND e.status = 'ACTIVATED' AND e.policy_version = 'DEC_2026_V1'
           AND e.free_months BETWEEN 1 AND 120
           AND e.starts_at <= NEW.starts_at AND NEW.starts_at < e.ends_at AND NEW.ends_at >= e.ends_at
           AND q.accepted_at <= NEW.activated_at AND q.total_amount_won = p.displayed_monthly_amount_won
           AND p.vat_included AND t.plan_code = p.plan_code AND t.member_limit = p.member_limit
           AND t.monthly_amount_won = p.displayed_monthly_amount_won
           AND (t.terms_code, t.terms_version, t.terms_content_hash)
               = (p.terms_code, p.terms_version, p.terms_content_hash)
           AND t.expires_at IS NULL
           AND t.agreement_reference = 'LAUNCH_TRIAL_QUOTE:' || q.id::text
           AND c.code = 'LAUNCH_DEC_2026_' || e.offer AND c.status = 'ACTIVE' AND NOT c.self_redeemable
           AND g.status = 'ACTIVE' AND g.starts_at = NEW.starts_at AND g.free_ends_at = NEW.ends_at
           AND g.redeemed_by_membership_id = q.quoted_by_membership_id
           AND s.id = NEW.subscription_id AND s.status = 'TRIAL' AND s.trial_ends_at = NEW.ends_at
           AND s.promotion_campaign_id = c.id
           AND o.closed_at IS NULL AND r.status = 'APPROVED'
           AND (r.registration_authority, office_license_key(r.real_estate_license_number), r.reviewed_at)
               = (e.registration_authority, office_license_key(e.real_estate_license_number), e.joined_at)
           AND (o.registration_authority, office_license_key(o.real_estate_license_number))
               = (e.registration_authority, office_license_key(e.real_estate_license_number))
           AND m.role = 'OWNER' AND m.status = 'APPROVED' AND u.account_status = 'ACTIVE'
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch trial entitlement does not match its approved records';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION billing_general_first_paid_open(target_office bigint)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (SELECT FROM billing_launch_trial_entitlement WHERE office_id = target_office)
       AND NOT EXISTS (SELECT FROM promotion_grant WHERE office_id = target_office)
       AND (
           EXISTS (
               SELECT FROM billing_invoice i
                WHERE i.invoice_kind = 'SUBSCRIPTION' AND i.office_id = target_office
                  AND i.paid_at IS NOT NULL)
           OR EXISTS (
               SELECT FROM billing_launch_promotion_enrollment e
                WHERE e.office_id = target_office AND e.status = 'INELIGIBLE' AND e.offer = 'NONE'
                  AND NOT EXISTS (
                      SELECT FROM billing_launch_promotion_target t
                       WHERE (t.policy_version, t.registration_authority, office_license_key(t.real_estate_license_number))
                           = (e.policy_version, e.registration_authority, office_license_key(e.real_estate_license_number)))));
$$;

CREATE OR REPLACE FUNCTION billing_guard_launch_paid_promotion_claim() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch paid promotion claim is durable';
    END IF;
    -- 같은 등록 신원은 철회하지 않은 신청을 하나만 가진다.
    PERFORM pg_advisory_xact_lock(hashtextextended(
        'billing:launch-paid-promotion-identity:' || NEW.registration_authority || ':'
            || office_license_key(NEW.real_estate_license_number), 0));
    IF EXISTS (
        SELECT FROM billing_launch_paid_promotion_claim x
         WHERE (x.registration_authority, office_license_key(x.real_estate_license_number))
               = (NEW.registration_authority, office_license_key(NEW.real_estate_license_number))
           AND NOT billing_launch_paid_promotion_withdrawn(x.contract_id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23505', MESSAGE = 'registration already holds the launch paid promotion';
    END IF;
    IF NOT EXISTS (
        SELECT FROM billing_flat_rate_contract c
          JOIN office o ON o.id = c.office_id
          JOIN billing_launch_paid_promotion_policy_revision p ON p.id = c.promotion_policy_revision_id
         WHERE c.id = NEW.contract_id AND c.office_id = NEW.office_id
           AND c.kind = 'LAUNCH_PAID_PROMOTION' AND p.program_code = NEW.program_code
           AND c.confirmed_at = NEW.claimed_at
           AND (o.registration_authority, o.real_estate_license_number)
               = (NEW.registration_authority, NEW.real_estate_license_number)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'launch paid promotion claim does not match its contract';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION billing_launch_paid_promotion_office_eligible(
    target_office bigint, exclude_special boolean, at timestamptz)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM office o
          JOIN subscription s ON s.office_id = o.id
         WHERE o.id = target_office AND o.closed_at IS NULL
           AND EXISTS (
               SELECT FROM office_registration r
                WHERE r.resulting_office_id = o.id AND r.status = 'APPROVED'
                  AND r.reviewed_at IS NOT NULL AND r.reviewed_at <= at
                  AND (r.registration_authority, office_license_key(r.real_estate_license_number))
                      = (o.registration_authority, office_license_key(o.real_estate_license_number)))
           AND s.status = 'PRE_PAYMENT' AND s.promotion_campaign_id IS NULL
           AND s.current_period_start IS NULL AND s.cycle_anchor_at IS NULL AND s.ended_at IS NULL
           AND s.trial_started_at IS NULL
           AND NOT EXISTS (
               SELECT FROM billing_launch_paid_promotion_claim c
                WHERE (c.registration_authority, office_license_key(c.real_estate_license_number))
                      = (o.registration_authority, office_license_key(o.real_estate_license_number))
                  AND NOT billing_launch_paid_promotion_withdrawn(c.contract_id))
           AND NOT EXISTS (
               SELECT FROM billing_launch_promotion_enrollment e
                WHERE (e.office_id = o.id
                       OR (e.registration_authority, office_license_key(e.real_estate_license_number))
                          = (o.registration_authority, office_license_key(o.real_estate_license_number)))
                  AND e.offer <> 'NONE')
           AND NOT EXISTS (SELECT FROM billing_launch_trial_entitlement WHERE office_id = o.id)
           AND NOT EXISTS (SELECT FROM promotion_grant WHERE office_id = o.id)
           AND NOT EXISTS (SELECT FROM billing_start_customer_agreement WHERE office_id = o.id)
           AND NOT EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = o.id)
           AND NOT EXISTS (SELECT FROM billing_flat_rate_contract WHERE office_id = o.id)
           AND NOT EXISTS (
               SELECT FROM billing_invoice i
                WHERE i.invoice_kind = 'SUBSCRIPTION' AND (i.office_id = o.id OR i.subscription_id = s.id))
           AND NOT EXISTS (SELECT FROM subscription_purchase_consent pc WHERE pc.subscription_id = s.id)
           AND (NOT exclude_special OR NOT EXISTS (
               SELECT FROM billing_launch_promotion_target t
                WHERE (t.registration_authority, office_license_key(t.real_estate_license_number))
                      = (o.registration_authority, office_license_key(o.real_estate_license_number)))));
$$;
