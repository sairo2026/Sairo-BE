CREATE TABLE billing_withdrawal_original (
    id UUID PRIMARY KEY,
    refund_id BIGINT NOT NULL REFERENCES billing_legal_withdrawal_case(refund_id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('RECEIPT','DECISION','CALENDAR','RETENTION_BASIS')),
    source TEXT NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL CHECK (recorded_at >= occurred_at),
    recorded_by BIGINT NOT NULL REFERENCES operator_account(id),
    digest CHAR(64) NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    encrypted_original TEXT,
    retention_class TEXT NOT NULL CHECK (retention_class IN ('TRANSACTION','COMPLAINT','OPERATIONAL_SHORT','BUSINESS_DOCUMENTED')),
    retention_due_at TIMESTAMPTZ NOT NULL CHECK (retention_due_at > occurred_at),
    retention_basis TEXT CHECK (retention_basis IN ('BUSINESS_CONTRACT','BUSINESS_DISPUTE','OTHER_OBLIGATION',
        'CONSUMER_WITHDRAWAL_RECORD','CONSUMER_COMPLAINT_RECORD',
        'CONSUMER_LIKE_WITHDRAWAL_RECORD','CONSUMER_LIKE_COMPLAINT_RECORD')),
    retention_basis_original_id UUID,
    retention_schedule_id UUID,
    documented_basis_until TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ CHECK (revoked_at >= recorded_at),
    purged_at TIMESTAMPTZ CHECK (purged_at >= recorded_at),
    UNIQUE (refund_id, kind, source, occurred_at, digest),
    UNIQUE (refund_id, id),
    FOREIGN KEY (refund_id, retention_basis_original_id)
        REFERENCES billing_withdrawal_original(refund_id, id),
    CHECK (
        (retention_class <> 'OPERATIONAL_SHORT' AND retention_basis IS NOT NULL
            AND retention_basis_original_id IS NOT NULL AND retention_basis_original_id <> id
            AND retention_schedule_id IS NOT NULL)
        OR (retention_class <> 'BUSINESS_DOCUMENTED' AND retention_basis IS NULL
            AND retention_basis_original_id IS NULL AND retention_schedule_id IS NULL)),
    CHECK (
        (kind = 'RETENTION_BASIS' AND documented_basis_until IS NOT NULL
            AND documented_basis_until > occurred_at AND retention_class = 'OPERATIONAL_SHORT')
        OR (kind <> 'RETENTION_BASIS' AND documented_basis_until IS NULL)),
    CHECK ((purged_at IS NULL) = (encrypted_original IS NOT NULL)),
    CHECK (
        (kind = 'RECEIPT' AND source IN ('APP_RECEIPT','WRITTEN_EXTRACT','SUPPORT_EXTRACT'))
        OR (kind = 'DECISION' AND source = 'SERVICE_AMOUNT_SNAPSHOT')
        OR (kind = 'CALENDAR' AND source = 'APPROVED_CALENDAR_VERSION')
        OR (kind = 'RETENTION_BASIS' AND source = 'BUSINESS_BASIS_SNAPSHOT'))
);

CREATE TABLE billing_withdrawal_retention_schedule (
    id UUID PRIMARY KEY,
    refund_id BIGINT NOT NULL REFERENCES billing_legal_withdrawal_case(refund_id) ON DELETE CASCADE,
    policy_version TEXT NOT NULL CHECK (policy_version ~ '^[A-Z][A-Z0-9_.-]{0,63}$'),
    basis TEXT NOT NULL CHECK (basis IN ('BUSINESS_CONTRACT','BUSINESS_DISPUTE','OTHER_OBLIGATION',
        'CONSUMER_WITHDRAWAL_RECORD','CONSUMER_COMPLAINT_RECORD',
        'CONSUMER_LIKE_WITHDRAWAL_RECORD','CONSUMER_LIKE_COMPLAINT_RECORD')),
    record_kind TEXT NOT NULL CHECK (record_kind IN ('RECEIPT','DECISION','CALENDAR')),
    anchor_at TIMESTAMPTZ NOT NULL,
    maximum_days INTEGER NOT NULL CHECK (maximum_days > 0),
    basis_original_id UUID NOT NULL,
    approved_by BIGINT NOT NULL REFERENCES operator_account(id),
    approved_at TIMESTAMPTZ NOT NULL CHECK (approved_at >= anchor_at),
    synthetic_only BOOLEAN NOT NULL,
    UNIQUE (refund_id, id),
    FOREIGN KEY (refund_id, basis_original_id)
        REFERENCES billing_withdrawal_original(refund_id, id) DEFERRABLE INITIALLY DEFERRED
);

ALTER TABLE billing_withdrawal_original
    ADD CONSTRAINT billing_withdrawal_original_approved_schedule_fk
    FOREIGN KEY (refund_id, retention_schedule_id)
        REFERENCES billing_withdrawal_retention_schedule(refund_id, id)
        DEFERRABLE INITIALLY DEFERRED;

CREATE INDEX ix_billing_withdrawal_original_purge
    ON billing_withdrawal_original (retention_due_at, id) WHERE purged_at IS NULL;

CREATE TABLE billing_withdrawal_original_hold (
    original_id UUID PRIMARY KEY,
    refund_id BIGINT NOT NULL UNIQUE,
    operator_id BIGINT NOT NULL REFERENCES operator_account(id),
    reason TEXT NOT NULL CHECK (reason IN ('LEGAL_DISPUTE','REGULATORY_REQUEST')),
    reviewed_at TIMESTAMPTZ NOT NULL,
    hold_until TIMESTAMPTZ NOT NULL CHECK (
        hold_until > reviewed_at AND hold_until <= reviewed_at + interval '2160 hours'),
    released_at TIMESTAMPTZ,
    released_by BIGINT REFERENCES operator_account(id),
    FOREIGN KEY (refund_id, original_id) REFERENCES billing_withdrawal_original(refund_id, id) ON DELETE CASCADE,
    CHECK ((released_at IS NULL AND released_by IS NULL)
        OR (released_at IS NOT NULL AND released_at >= reviewed_at AND released_by IS NOT NULL))
);

CREATE TABLE billing_withdrawal_original_review (
    determination_id BIGINT NOT NULL REFERENCES billing_legal_withdrawal_evidence(id) ON DELETE CASCADE,
    operator_id BIGINT NOT NULL REFERENCES operator_account(id),
    evidence_digest CHAR(64) NOT NULL CHECK (evidence_digest ~ '^[0-9a-f]{64}$'),
    reviewed_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (determination_id, operator_id)
);

CREATE VIEW billing_withdrawal_operational_closed AS
SELECT o.id
FROM billing_withdrawal_original o JOIN refund_request r ON r.id = o.refund_id
WHERE o.retention_class = 'OPERATIONAL_SHORT'
  AND (o.revoked_at IS NOT NULL OR r.status IN ('COMPLETED','REJECTED'));

CREATE VIEW billing_withdrawal_parent_retention_pending AS
SELECT original.id, original.refund_id
FROM billing_withdrawal_original original
WHERE original.purged_at IS NULL OR original.retention_due_at > statement_timestamp()
   OR EXISTS (SELECT FROM billing_withdrawal_original_hold hold
       WHERE hold.original_id = original.id AND hold.released_at IS NULL
         AND hold.hold_until > statement_timestamp());

CREATE FUNCTION public.sairo_protect_withdrawal_original_delete() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF EXISTS (SELECT FROM public.billing_withdrawal_parent_retention_pending WHERE id = OLD.id) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Withdrawal evidence retention is still pending';
    END IF;
    RETURN OLD;
END;
$$;

CREATE TRIGGER protect_withdrawal_original_delete
BEFORE DELETE ON billing_withdrawal_original
FOR EACH ROW EXECUTE FUNCTION public.sairo_protect_withdrawal_original_delete();

REVOKE ALL ON FUNCTION public.sairo_protect_withdrawal_original_delete() FROM PUBLIC;

CREATE FUNCTION public.sairo_place_withdrawal_original_hold(
    p_refund bigint, p_original uuid, p_operator bigint, p_reason text, p_until timestamptz)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    reviewed timestamptz := clock_timestamp();
BEGIN
    IF p_until IS NULL OR p_until <= reviewed OR p_until > reviewed + interval '2160 hours' THEN
        RETURN false;
    END IF;
    PERFORM 1 FROM public.billing_withdrawal_original
    WHERE id = p_original AND refund_id = p_refund AND revoked_at IS NULL AND purged_at IS NULL
      AND retention_class <> 'OPERATIONAL_SHORT' AND retention_due_at > reviewed FOR UPDATE;
    IF NOT FOUND THEN
        RETURN false;
    END IF;

    INSERT INTO public.billing_withdrawal_original_hold (original_id, refund_id, operator_id, reason, reviewed_at, hold_until)
    VALUES (p_original, p_refund, p_operator, p_reason, reviewed, p_until)
    ON CONFLICT DO NOTHING;
    RETURN FOUND;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_place_withdrawal_original_hold(bigint, uuid, bigint, text, timestamptz) FROM PUBLIC;

CREATE FUNCTION public.sairo_release_withdrawal_original_hold(p_refund bigint, p_original uuid, p_operator bigint)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    released timestamptz := clock_timestamp();
BEGIN
    PERFORM 1 FROM public.billing_withdrawal_original
    WHERE id = p_original AND refund_id = p_refund AND purged_at IS NULL FOR UPDATE;
    IF NOT FOUND THEN
        RETURN false;
    END IF;

    UPDATE public.billing_withdrawal_original_hold SET released_at = released, released_by = p_operator
    WHERE original_id = p_original AND released_at IS NULL AND hold_until > released;
    RETURN FOUND;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_release_withdrawal_original_hold(bigint, uuid, bigint) FROM PUBLIC;

CREATE FUNCTION public.sairo_purge_withdrawal_originals() RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    cutoff timestamptz := clock_timestamp();
    due_ids uuid[];
    affected integer;
BEGIN
    SELECT ARRAY(
        SELECT original.id FROM public.billing_withdrawal_original original
        WHERE original.purged_at IS NULL
          AND (original.retention_due_at <= cutoff OR EXISTS (
              SELECT FROM public.billing_withdrawal_operational_closed WHERE id = original.id))
          AND NOT EXISTS (SELECT FROM public.billing_withdrawal_original_hold
              WHERE original_id = original.id AND released_at IS NULL AND hold_until > cutoff)
        ORDER BY original.retention_due_at, original.id LIMIT 100 FOR UPDATE SKIP LOCKED
    ) INTO due_ids;

    IF cardinality(due_ids) = 0 THEN
        RETURN 0;
    END IF;

    -- 잠금을 획득한 뒤 별도 문에서 보류 여부를 다시 확인한다.
    UPDATE public.billing_withdrawal_original original
    SET encrypted_original = NULL, purged_at = cutoff
    WHERE original.id = ANY(due_ids)
      AND original.purged_at IS NULL
      AND NOT EXISTS (SELECT FROM public.billing_withdrawal_original_hold
          WHERE original_id = original.id AND released_at IS NULL AND hold_until > cutoff);
    GET DIAGNOSTICS affected = ROW_COUNT;
    RETURN affected;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_purge_withdrawal_originals() FROM PUBLIC;
