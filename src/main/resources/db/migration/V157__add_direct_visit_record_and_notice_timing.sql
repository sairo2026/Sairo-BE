SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE public.visit_coordination
    ADD COLUMN record_origin VARCHAR(20);
ALTER TABLE public.visit_coordination
    DROP CONSTRAINT ck_visit_coordination_deferred_customer,
    ADD CONSTRAINT ck_visit_coordination_deferred_customer CHECK (
        customer_id IS NOT NULL
        OR status IN ('TIME_COLLECTING', 'CANCELLED')
        OR record_origin IS NOT NULL) NOT VALID,
    ADD CONSTRAINT ck_visit_coordination_record_origin CHECK (
        record_origin IS NULL
        OR (record_origin = 'STAFF_DIRECT'
            AND status IN ('VISIT_COMPLETED', 'VISIT_INCOMPLETE'))) NOT VALID;
ALTER TABLE public.visit_coordination
    VALIDATE CONSTRAINT ck_visit_coordination_deferred_customer;
ALTER TABLE public.visit_coordination
    VALIDATE CONSTRAINT ck_visit_coordination_record_origin;

CREATE OR REPLACE FUNCTION public.sairo_guard_visit_customer_attachment() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF OLD.customer_id IS NOT NULL
        OR (OLD.status <> 'TIME_COLLECTING' AND OLD.record_origin IS NULL) THEN
        RAISE EXCEPTION 'visit customer cannot be replaced' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION public.sairo_guard_visit_record_origin() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION 'visit record origin cannot be changed' USING ERRCODE = '23514';
END;
$$;
REVOKE ALL ON FUNCTION public.sairo_guard_visit_record_origin() FROM PUBLIC;
CREATE TRIGGER sairo_guard_visit_record_origin
    BEFORE UPDATE OF record_origin ON public.visit_coordination
    FOR EACH ROW WHEN (OLD.record_origin IS DISTINCT FROM NEW.record_origin)
    EXECUTE FUNCTION public.sairo_guard_visit_record_origin();

CREATE TABLE public.contract_notice_timing (
    office_id                BIGINT      NOT NULL REFERENCES public.office (id) ON DELETE CASCADE,
    notice_kind              VARCHAR(20) NOT NULL
        CHECK (notice_kind IN ('LEASE_EXPIRY', 'INTERIM', 'BALANCE', 'MOVE_IN')),
    lead_days                SMALLINT[],
    changed_at               TIMESTAMPTZ NOT NULL,
    changed_by_membership_id BIGINT      NOT NULL,
    PRIMARY KEY (office_id, notice_kind),
    FOREIGN KEY (changed_by_membership_id, office_id)
        REFERENCES public.office_membership (id, office_id),
    CHECK (notice_kind <> 'LEASE_EXPIRY' OR lead_days IS NULL),
    CHECK (lead_days IS NULL
           OR (cardinality(lead_days) <= 6
               AND array_position(lead_days, NULL) IS NULL
               AND 1 <= ALL (lead_days)
               AND 90 >= ALL (lead_days)))
);
