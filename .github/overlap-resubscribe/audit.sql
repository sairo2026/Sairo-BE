\set ON_ERROR_STOP on
BEGIN;
CREATE SCHEMA audit;
CREATE TABLE audit.lock_event (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, at timestamptz NOT NULL DEFAULT clock_timestamp(), name text, owner text, kind text);
CREATE TABLE audit.send_event (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, at timestamptz NOT NULL DEFAULT clock_timestamp(), delivery_id bigint);
CREATE TABLE audit.billing_change (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, at timestamptz NOT NULL DEFAULT clock_timestamp(), source inet DEFAULT inet_client_addr(), office_id bigint, change text);
CREATE FUNCTION audit.note_subscription() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
    INSERT INTO audit.billing_change (office_id, change)
    VALUES (NEW.office_id, format('subscription %s -> %s, period end %s -> %s, past due since %s', OLD.status, NEW.status,
                                  OLD.current_period_end, NEW.current_period_end, NEW.past_due_since));
    RETURN NULL;
END;
$$;
CREATE FUNCTION audit.note_invoice() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
    INSERT INTO audit.billing_change (office_id, change)
    VALUES (NEW.office_id, format('invoice %s %s won, %s -> %s, from %s', NEW.id, NEW.amount,
                                  CASE WHEN TG_OP = 'UPDATE' THEN OLD.status ELSE 'none' END, NEW.status, NEW.billing_period_start));
    RETURN NULL;
END;
$$;
CREATE FUNCTION audit.note_lock() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
    INSERT INTO audit.lock_event (name, owner, kind)
    VALUES (NEW.name, NEW.locked_by,
            CASE WHEN TG_OP = 'INSERT' THEN 'start' WHEN (NEW.locked_at, NEW.locked_by) IS DISTINCT FROM (OLD.locked_at, OLD.locked_by) THEN 'start' ELSE 'end' END);
    RETURN NULL;
END;
$$;
CREATE FUNCTION audit.note_send() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
    INSERT INTO audit.send_event (delivery_id) VALUES (NEW.id);
    RETURN NULL;
END;
$$;
CREATE FUNCTION audit.release_lock() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
    NEW.lock_until := NEW.locked_at - interval '1 hour';
    RETURN NEW;
END;
$$;
CREATE TRIGGER audit_note_lock AFTER INSERT OR UPDATE ON public.shedlock FOR EACH ROW EXECUTE FUNCTION audit.note_lock();
CREATE TRIGGER audit_note_subscription AFTER UPDATE ON public.subscription FOR EACH ROW
    WHEN (NEW.status IS DISTINCT FROM OLD.status OR NEW.current_period_end IS DISTINCT FROM OLD.current_period_end
          OR NEW.past_due_since IS DISTINCT FROM OLD.past_due_since)
    EXECUTE FUNCTION audit.note_subscription();
CREATE TRIGGER audit_note_invoice_insert AFTER INSERT ON public.billing_invoice FOR EACH ROW EXECUTE FUNCTION audit.note_invoice();
CREATE TRIGGER audit_note_invoice_update AFTER UPDATE ON public.billing_invoice FOR EACH ROW
    WHEN (NEW.status IS DISTINCT FROM OLD.status) EXECUTE FUNCTION audit.note_invoice();
CREATE TRIGGER audit_note_send AFTER UPDATE ON public.notification_delivery FOR EACH ROW
    WHEN (NEW.last_error_code = 'SEND_IN_PROGRESS' AND NEW.last_attempted_at IS DISTINCT FROM OLD.last_attempted_at)
    EXECUTE FUNCTION audit.note_send();
COMMIT;
