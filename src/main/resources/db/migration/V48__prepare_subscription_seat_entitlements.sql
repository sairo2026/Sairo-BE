CREATE TABLE billing_seat_plan (
    code text PRIMARY KEY,
    display_name text NOT NULL,
    member_limit integer CHECK (member_limit > 0),
    monthly_amount_won bigint CHECK (monthly_amount_won > 0),
    CONSTRAINT ck_billing_seat_plan_terms CHECK (
        (code = 'BUSINESS_MAX' AND member_limit IS NULL AND monthly_amount_won IS NULL)
        OR (code IN ('PERSONAL', 'PRO', 'BUSINESS') AND member_limit IS NOT NULL AND monthly_amount_won IS NOT NULL)
    )
);

INSERT INTO billing_seat_plan (code, display_name, member_limit, monthly_amount_won) VALUES
    ('PERSONAL', '개인', 1, 39000),
    ('PRO', '프로', 3, 59000),
    ('BUSINESS', '비즈니스', 5, 79000),
    ('BUSINESS_MAX', '비즈니스 맥스', NULL, NULL);

CREATE TABLE billing_office_seat_fence (
    office_id bigint PRIMARY KEY REFERENCES office(id) ON DELETE CASCADE,
    revision bigint NOT NULL DEFAULT 0
);

CREATE TABLE billing_office_seat_term (
    office_id bigint NOT NULL REFERENCES office(id),
    revision bigint NOT NULL,
    plan_code text NOT NULL REFERENCES billing_seat_plan(code),
    member_limit integer NOT NULL CHECK (member_limit > 0),
    monthly_amount_won bigint NOT NULL CHECK (monthly_amount_won > 0),
    terms_code varchar(30) NOT NULL,
    terms_version varchar(20) NOT NULL,
    terms_content_hash char(64) NOT NULL,
    agreement_reference text NOT NULL CHECK (length(btrim(agreement_reference)) BETWEEN 1 AND 200),
    activated_at timestamptz NOT NULL,
    expires_at timestamptz CHECK (expires_at > activated_at),
    PRIMARY KEY (office_id, revision),
    FOREIGN KEY (terms_code, terms_version) REFERENCES terms_catalog(terms_code, terms_version)
);

COMMENT ON TABLE billing_seat_plan IS '신규 좌석 요금제 초안이다. 기존 가격표, 구매 동의, 청구서를 전환하거나 수정하지 않는다.';
COMMENT ON TABLE billing_office_seat_term IS '별도 승인된 계약의 정원과 월액 스냅샷이다. 이전 계약 행을 보존한다. V48은 운영 구독에 좌석 계약을 생성하지 않는다.';
COMMENT ON COLUMN billing_office_seat_term.agreement_reference IS '서명된 계약 증거의 내부 참조다. 계약 원본이나 개인정보를 이 필드에 저장하지 않는다.';

CREATE FUNCTION billing_count_office_seats(target_office bigint, excluded_membership bigint DEFAULT NULL)
RETURNS bigint LANGUAGE sql STABLE AS $$
    SELECT count(*)
      FROM office_membership m
      JOIN app_user u ON u.id = m.user_id AND u.account_status = 'ACTIVE'
     WHERE m.office_id = target_office AND m.status = 'APPROVED'
       AND (excluded_membership IS NULL OR m.id <> excluded_membership);
$$;

CREATE FUNCTION billing_lock_office_seats(target_office bigint)
RETURNS bigint LANGUAGE sql VOLATILE AS $$
    INSERT INTO billing_office_seat_fence (office_id, revision) VALUES (target_office, 1)
    ON CONFLICT (office_id) DO UPDATE SET revision = billing_office_seat_fence.revision + 1
    RETURNING revision;
$$;

CREATE FUNCTION billing_validate_office_seats(target_office bigint, occupied bigint) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE
    term billing_office_seat_term%ROWTYPE;
BEGIN
    SELECT * INTO term FROM billing_office_seat_term
     WHERE office_id = target_office ORDER BY revision DESC LIMIT 1;
    IF FOUND AND (occupied > term.member_limit OR term.expires_at <= clock_timestamp()) THEN
        RAISE EXCEPTION USING ERRCODE = '23P50', MESSAGE = 'office seat capacity exceeded';
    END IF;
END;
$$;

CREATE FUNCTION billing_guard_membership_seats() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    active_account boolean;
BEGIN
    IF NEW.status <> 'APPROVED' THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.status = 'APPROVED'
       AND OLD.office_id = NEW.office_id AND OLD.user_id = NEW.user_id THEN
        RETURN NEW;
    END IF;

    -- 계정 활성 상태와 소속 활성화를 사용자 행, 사무소 정원 행 순서로 직렬화한다.
    SELECT account_status = 'ACTIVE' INTO active_account FROM app_user WHERE id = NEW.user_id FOR SHARE;
    IF active_account THEN
        PERFORM billing_lock_office_seats(NEW.office_id);
        PERFORM billing_validate_office_seats(NEW.office_id, billing_count_office_seats(NEW.office_id, NEW.id) + 1);
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_membership_seats
BEFORE INSERT OR UPDATE OF status, office_id, user_id ON office_membership
FOR EACH ROW EXECUTE FUNCTION billing_guard_membership_seats();

CREATE FUNCTION billing_guard_reactivated_account_seats() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target_office bigint;
BEGIN
    FOR target_office IN SELECT office_id FROM office_membership
        WHERE user_id = NEW.id AND status = 'APPROVED' ORDER BY office_id
    LOOP
        PERFORM billing_lock_office_seats(target_office);
        PERFORM billing_validate_office_seats(target_office, billing_count_office_seats(target_office));
    END LOOP;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_reactivated_account_seats
AFTER UPDATE OF account_status ON app_user
FOR EACH ROW WHEN (OLD.account_status <> 'ACTIVE' AND NEW.account_status = 'ACTIVE')
EXECUTE FUNCTION billing_guard_reactivated_account_seats();

CREATE FUNCTION billing_record_office_seat_term() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    plan billing_seat_plan%ROWTYPE;
BEGIN
    NEW.revision := billing_lock_office_seats(NEW.office_id);
    NEW.activated_at := clock_timestamp();
    SELECT * INTO STRICT plan FROM billing_seat_plan WHERE code = NEW.plan_code;
    SELECT content_hash INTO STRICT NEW.terms_content_hash FROM terms_catalog
     WHERE terms_code = NEW.terms_code AND terms_version = NEW.terms_version
       AND effective_at <= NEW.activated_at;
    IF plan.member_limit IS NOT NULL AND
       (NEW.member_limit <> plan.member_limit OR NEW.monthly_amount_won <> plan.monthly_amount_won) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'standard seat terms must match the seat plan';
    END IF;
    IF billing_count_office_seats(NEW.office_id) > NEW.member_limit THEN
        RAISE EXCEPTION USING ERRCODE = '23P50', MESSAGE = 'office seat capacity exceeded';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_record_office_seat_term BEFORE INSERT ON billing_office_seat_term
FOR EACH ROW EXECUTE FUNCTION billing_record_office_seat_term();
