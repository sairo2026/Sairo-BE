-- Only the initial approver availability phase can start without a customer.
-- No existing rows or composite customer/office foreign keys are rewritten.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE public.visit_coordination
    ALTER COLUMN customer_id DROP NOT NULL,
    ADD CONSTRAINT ck_visit_coordination_deferred_customer
        CHECK (customer_id IS NOT NULL OR status IN ('TIME_COLLECTING', 'CANCELLED'));

-- Keep the customer identity of issued links immutable even for an older writer.
CREATE FUNCTION public.sairo_guard_visit_customer_attachment() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF OLD.customer_id IS NOT NULL OR OLD.status <> 'TIME_COLLECTING' THEN
        RAISE EXCEPTION 'visit customer cannot be replaced' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION public.sairo_guard_visit_customer_attachment() FROM PUBLIC;
CREATE TRIGGER sairo_guard_visit_customer_attachment
    BEFORE UPDATE OF customer_id ON public.visit_coordination
    FOR EACH ROW WHEN (OLD.customer_id IS DISTINCT FROM NEW.customer_id)
    EXECUTE FUNCTION public.sairo_guard_visit_customer_attachment();

CREATE FUNCTION public.sairo_require_visit_link_customer() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM public.visit_coordination
        WHERE id = NEW.coordination_id AND customer_id IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'visit customer is required for a customer link' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION public.sairo_require_visit_link_customer() FROM PUBLIC;
CREATE TRIGGER sairo_require_visit_link_customer
    BEFORE INSERT OR UPDATE OF coordination_id ON public.visit_customer_link
    FOR EACH ROW EXECUTE FUNCTION public.sairo_require_visit_link_customer();
