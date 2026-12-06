ALTER TABLE billing_launch_promotion_policy_revision
    ADD COLUMN public_title varchar(80)
        CHECK (public_title IS NULL OR length(btrim(public_title)) BETWEEN 1 AND 80),
    ADD COLUMN public_description varchar(500)
        CHECK (public_description IS NULL OR length(btrim(public_description)) BETWEEN 1 AND 500),
    ADD COLUMN internal_description varchar(1000)
        CHECK (internal_description IS NULL OR length(btrim(internal_description)) BETWEEN 1 AND 1000),
    ADD COLUMN capacity integer CHECK (capacity IS NULL OR capacity BETWEEN 1 AND 100000);

CREATE OR REPLACE FUNCTION billing_guard_launch_enrollment_policy_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    selected_revision bigint;
    selected_months integer;
BEGIN
    IF TG_OP = 'INSERT' THEN
        PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-policy', 0));
        IF NEW.offer IN ('INTERVIEW', 'OUTREACH') THEN
            NEW.free_months := CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END;
        ELSIF NEW.offer = 'GENERAL' THEN
            SELECT p.id, p.free_months INTO selected_revision, selected_months
              FROM billing_launch_promotion_policy_revision p
             WHERE p.approved_at IS NOT NULL
               AND CASE WHEN p.proposed_by_operator_id IS NULL THEN p.effective_at ELSE greatest(p.effective_at, p.approved_at) END <= NEW.joined_at
             ORDER BY CASE WHEN p.proposed_by_operator_id IS NULL THEN p.effective_at ELSE greatest(p.effective_at, p.approved_at) END DESC, p.id DESC LIMIT 1;
            IF selected_revision IS NULL OR NEW.policy_revision_id IS DISTINCT FROM selected_revision
               OR NEW.free_months <> selected_months OR NOT EXISTS (
                   SELECT FROM billing_launch_promotion_policy_revision p WHERE p.id = selected_revision
                     AND p.action IN ('SCHEDULE', 'RESUME', 'EXTEND')
                     AND (NEW.joined_at AT TIME ZONE 'Asia/Seoul')::date
                         BETWEEN p.joined_from AND p.joined_through
                     AND (p.capacity IS NULL OR (
                         SELECT count(*) FROM billing_launch_promotion_enrollment x
                          WHERE x.policy_revision_id = p.id AND x.offer = 'GENERAL') < p.capacity)) THEN
                RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'general enrollment requires an approved effective policy';
            END IF;
        ELSIF NEW.free_months <> 0 THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'ineligible enrollment cannot have free months';
        END IF;
    ELSIF TG_OP = 'UPDATE' THEN
        IF NEW.policy_revision_id IS DISTINCT FROM OLD.policy_revision_id
           OR (NEW.offer = OLD.offer AND NEW.free_months <> OLD.free_months)
           OR (NEW.offer <> OLD.offer AND NEW.free_months <> OLD.free_months
               AND NEW.free_months <> CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'enrollment policy snapshot is immutable';
        END IF;
        IF NEW.offer <> OLD.offer THEN
            NEW.free_months := CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END;
        END IF;
    END IF;
    RETURN NEW;
END;
$$;


COMMENT ON COLUMN billing_launch_promotion_policy_revision.public_title IS '고객에게 공개하는 프로모션 제목이다. 승인 뒤에는 바꿀 수 없다.';
COMMENT ON COLUMN billing_launch_promotion_policy_revision.public_description IS '고객에게 공개하는 프로모션 설명이다. 승인 뒤에는 바꿀 수 없다.';
COMMENT ON COLUMN billing_launch_promotion_policy_revision.internal_description IS '운영자만 보는 내부 설명이다. 고객 응답에는 나가지 않는다.';
COMMENT ON COLUMN billing_launch_promotion_policy_revision.capacity IS '이 개정 하나를 근거로 일반 혜택에 기록할 수 있는 사무소 수의 상한이다. 개정마다 따로 센다. 비어 있으면 상한이 없다. 이미 기록된 사무소의 혜택은 줄이지 않는다.';
