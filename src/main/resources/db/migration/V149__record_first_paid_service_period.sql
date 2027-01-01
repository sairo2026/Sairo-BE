-- Preserve the original invoice. Only the first verified payment can
-- establish a separate month of paid access. Existing rows stay unchanged.
ALTER TABLE billing_invoice ADD COLUMN service_period_end timestamptz;

CREATE FUNCTION billing_guard_first_paid_service_period() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.service_period_end IS NOT NULL THEN
        IF NEW.paid_at IS DISTINCT FROM OLD.paid_at
           OR NEW.service_period_end IS DISTINCT FROM OLD.service_period_end THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'paid service period is immutable';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.service_period_end IS NULL THEN
        RETURN NEW;
    END IF;
    IF TG_OP <> 'UPDATE' OR OLD.paid_at IS NOT NULL
       OR OLD.status NOT IN ('PROCESSING', 'VERIFYING')
       OR NEW.status <> 'PAID' OR NEW.invoice_kind <> 'SUBSCRIPTION'
       OR NEW.paid_at IS NULL OR NEW.billing_period_start IS NULL
       OR NOT isfinite(NEW.paid_at)
       OR NEW.paid_at < date_trunc('second', NEW.billing_period_start)
       OR NEW.service_period_end <> ((NEW.paid_at AT TIME ZONE 'Asia/Seoul')
                                     + interval '1 month') AT TIME ZONE 'Asia/Seoul'
       OR NOT EXISTS (
           SELECT FROM billing_flat_rate_paid_consent pc
             JOIN billing_flat_rate_contract c ON c.id = pc.contract_id AND c.office_id = pc.office_id
            WHERE pc.purchase_consent_id = NEW.purchase_consent_id AND pc.office_id = NEW.office_id
              AND ((c.kind = 'GENERAL_FIRST_PAID' AND c.monthly_amount_won = NEW.amount)
                   OR (c.kind = 'LAUNCH_PAID_PROMOTION' AND c.promotion_first_amount_won = NEW.amount)))
       OR EXISTS (
           SELECT FROM billing_invoice i WHERE i.subscription_id = NEW.subscription_id
             AND i.invoice_kind = 'SUBSCRIPTION' AND i.id <> NEW.id AND i.paid_at IS NOT NULL) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'invalid first paid service period';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_first_paid_service_period
    BEFORE INSERT OR UPDATE ON billing_invoice
    FOR EACH ROW EXECUTE FUNCTION billing_guard_first_paid_service_period();

COMMENT ON COLUMN billing_invoice.service_period_end IS
    '최초 유료 승인 시각부터 한 달의 종료 시각. 무료 혜택은 제외한다. 별도 기간이 없으면 발행 기간을 쓴다.';
