-- 사무소 단위 실결제 개방 이력. 운영자가 사유와 함께 열고 닫으며 이력으로만 남기고, 행이 없는 사무소는 닫힘이다. 환경 허용 목록과 별개이며 환경이 허용한 범위를 줄이지 않는다.
CREATE TABLE billing_live_office_opening_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    office_id bigint NOT NULL REFERENCES office(id),
    action varchar(5) NOT NULL CHECK (action IN ('OPEN', 'CLOSE')),
    operator_id bigint NOT NULL REFERENCES operator_account(id),
    reason varchar(500) NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 500),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX ix_billing_live_office_opening_office ON billing_live_office_opening_event (office_id, id DESC);

CREATE FUNCTION billing_live_office_open(target_office bigint) RETURNS boolean
LANGUAGE sql STABLE AS $$
    SELECT COALESCE((
        SELECT e.action = 'OPEN'
          FROM billing_live_office_opening_event e
         WHERE e.office_id = target_office
         ORDER BY e.id DESC LIMIT 1), false);
$$;

CREATE FUNCTION billing_guard_live_office_opening_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'live office opening history is durable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:live-office-opening:' || NEW.office_id, 0));
    NEW.recorded_at := clock_timestamp();
    IF NEW.action = 'OPEN' AND billing_live_office_open(NEW.office_id) THEN
        RAISE EXCEPTION USING ERRCODE = '23505', MESSAGE = 'office is already open for live billing';
    END IF;
    IF NEW.action = 'CLOSE' AND NOT billing_live_office_open(NEW.office_id) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'office is not open for live billing';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_live_office_opening_event
BEFORE INSERT OR UPDATE OR DELETE ON billing_live_office_opening_event
FOR EACH ROW EXECUTE FUNCTION billing_guard_live_office_opening_event();

COMMENT ON TABLE billing_live_office_opening_event IS '사무소 단위 실결제 개방과 닫기 이력이다. 최신 행이 OPEN인 사무소만 열려 있고 행이 없으면 닫힘이다. 환경 허용 목록과 별개이며 지우거나 고칠 수 없다';
COMMENT ON COLUMN billing_live_office_opening_event.action IS 'OPEN 개방, CLOSE 닫기';
COMMENT ON COLUMN billing_live_office_opening_event.operator_id IS '개방·닫기를 실행한 운영자 계정';
COMMENT ON COLUMN billing_live_office_opening_event.reason IS '운영자가 적은 개방·닫기 사유(1자 이상 500자 이하)';
