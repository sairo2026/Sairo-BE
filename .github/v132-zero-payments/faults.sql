CREATE SCHEMA fault;
CREATE SEQUENCE fault.applied;
CREATE SEQUENCE fault.recovered;
CREATE SEQUENCE fault.confirmed;
CREATE FUNCTION fault.once() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
    IF OLD.status = 'PROCESSING' AND NEW.status = 'PAID' AND nextval('fault.applied') = 1 THEN
        RAISE EXCEPTION 'forced failure of the approval update';
    ELSIF NEW.status = 'VERIFYING' AND OLD.status = 'PROCESSING' AND nextval('fault.recovered') = 1 THEN
        RAISE EXCEPTION 'forced failure of the recovery update';
    ELSIF OLD.status = 'VERIFYING' AND NEW.status = 'PAID' AND nextval('fault.confirmed') = 1 THEN
        RAISE EXCEPTION 'forced failure of the confirmation update';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER fault_once BEFORE UPDATE ON public.billing_invoice
FOR EACH ROW WHEN (NEW.office_id = 231) EXECUTE FUNCTION fault.once();
