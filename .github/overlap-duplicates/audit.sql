\set ON_ERROR_STOP on
BEGIN;
CREATE SCHEMA audit;
CREATE TABLE audit.lock_event (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, at timestamptz NOT NULL DEFAULT clock_timestamp(), name text, owner text, kind text);
CREATE TABLE audit.send_event (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, at timestamptz NOT NULL DEFAULT clock_timestamp(), delivery_id bigint);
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
CREATE TRIGGER audit_note_send AFTER UPDATE ON public.notification_delivery FOR EACH ROW
    WHEN (NEW.last_error_code = 'SEND_IN_PROGRESS' AND NEW.last_attempted_at IS DISTINCT FROM OLD.last_attempted_at)
    EXECUTE FUNCTION audit.note_send();
COMMIT;
