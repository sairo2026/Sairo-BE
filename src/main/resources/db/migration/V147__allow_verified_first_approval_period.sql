-- Keep issued invoice periods immutable and old runtimes compatible.
-- The same calendar checks apply to both invoice and PG approval anchors.
CREATE OR REPLACE FUNCTION billing_guard_launch_paid_promotion_benefit() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    contract billing_flat_rate_contract%ROWTYPE;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'launch paid promotion benefit is immutable';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-trial:' || NEW.office_id, 0));
    SELECT * INTO contract FROM billing_flat_rate_contract WHERE id = NEW.contract_id;
    IF NOT FOUND
       OR contract.kind <> 'LAUNCH_PAID_PROMOTION' OR contract.office_id <> NEW.office_id
       OR EXISTS (SELECT FROM billing_launch_paid_promotion_withdrawal w WHERE w.contract_id = contract.id)
       OR NEW.normal_monthly_amount_won <> contract.monthly_amount_won
       OR NEW.first_payment_amount_won <> contract.promotion_first_amount_won
       OR NEW.free_months <> contract.promotion_free_months
       OR NEW.paid_period_ends_at <> ((NEW.paid_period_starts_at AT TIME ZONE 'Asia/Seoul')
                                      + interval '1 month') AT TIME ZONE 'Asia/Seoul'
       OR NEW.free_period_ends_at <> ((NEW.paid_period_starts_at AT TIME ZONE 'Asia/Seoul')
                                      + make_interval(months => 1 + contract.promotion_free_months))
                                     AT TIME ZONE 'Asia/Seoul'
       OR NOT EXISTS (
            SELECT FROM billing_invoice i
              JOIN subscription s ON s.id = i.subscription_id
             WHERE i.id = NEW.first_invoice_id AND i.office_id = NEW.office_id
               AND s.id = NEW.subscription_id AND s.office_id = NEW.office_id
               AND i.invoice_kind = 'SUBSCRIPTION' AND i.status = 'PAID' AND i.paid_at IS NOT NULL
               AND i.amount = contract.promotion_first_amount_won
               AND ((i.billing_period_start = NEW.paid_period_starts_at
                     AND i.billing_period_end = NEW.paid_period_ends_at)
                    OR (i.paid_at = NEW.paid_period_starts_at
                        AND i.paid_at >= date_trunc('second', i.billing_period_start)
                        AND i.paid_at <= NEW.recorded_at))
               AND EXISTS (
                   SELECT FROM billing_flat_rate_paid_consent pc
                    WHERE pc.contract_id = contract.id AND pc.purchase_consent_id = i.purchase_consent_id))
       OR EXISTS (
            SELECT FROM billing_invoice other
             WHERE other.invoice_kind = 'SUBSCRIPTION' AND other.office_id = NEW.office_id
               AND other.paid_at IS NOT NULL AND other.id <> NEW.first_invoice_id) THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'launch paid promotion benefit does not match its first payment';
    END IF;
    RETURN NEW;
END;
$$;
