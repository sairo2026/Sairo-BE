ALTER TABLE billing_flat_rate_paid_consent
    DROP CONSTRAINT ck_billing_flat_rate_paid_consent_statement_version;

ALTER TABLE billing_flat_rate_paid_consent
    ADD CONSTRAINT ck_billing_flat_rate_paid_consent_statement_version
    CHECK (statement_version IN ('FLAT_RATE_PAID_CONVERSION_V1', 'FLAT_RATE_PAID_RECONSENT_V1',
                                 'FLAT_RATE_PAID_CONVERSION_V2', 'FLAT_RATE_PAID_RECONSENT_V2',
                                 'LAUNCH_PAID_PROMOTION_CONSENT_V1', 'LAUNCH_PAID_PROMOTION_CONSENT_V2',
                                 'LAUNCH_RENEWAL_CONSENT_V2'));

CREATE TABLE billing_general_flat_rate_evidence (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    contract_id uuid NOT NULL REFERENCES billing_flat_rate_contract(id),
    paid_consent_id uuid UNIQUE REFERENCES billing_flat_rate_paid_consent(id),
    subscription_id bigint NOT NULL REFERENCES subscription(id),
    office_id bigint NOT NULL REFERENCES office(id),
    membership_id bigint NOT NULL,
    user_id bigint NOT NULL REFERENCES app_user(id),
    terms_version text NOT NULL,
    terms_hash char(64) NOT NULL CHECK (terms_hash ~ '^[0-9a-f]{64}$'),
    amount_limit bigint NOT NULL CHECK (amount_limit > 0),
    statement_version text NOT NULL,
    statement_text text NOT NULL CHECK (length(statement_text) BETWEEN 1 AND 2000),
    statement_hash char(64) NOT NULL CHECK (
        statement_hash = encode(sha256(convert_to(statement_text, 'UTF8')), 'hex')),
    check_items jsonb NOT NULL,
    acknowledged_at timestamptz NOT NULL,
    billing_key_registered_at timestamptz,
    FOREIGN KEY (membership_id, office_id) REFERENCES office_membership (id, office_id),
    CHECK ((paid_consent_id IS NULL) = (billing_key_registered_at IS NULL)),
    CHECK (jsonb_typeof(check_items) = 'array' AND jsonb_array_length(check_items) = 2),
    CHECK ((paid_consent_id IS NULL AND statement_version = 'FLAT_RATE_CONTRACT_V2'
            AND check_items->0->>'code' = 'FLAT_CONTRACT_CONFIRM_V2'
            AND check_items->1->>'code' = 'FLAT_CONTRACT_REFUND_ACK_V2')
        OR (paid_consent_id IS NOT NULL AND statement_version = 'FLAT_RATE_PAID_CONVERSION_V2'
            AND check_items->0->>'code' = 'FLAT_CONVERSION_RECURRING_V2'
            AND check_items->1->>'code' = 'FLAT_CONVERSION_REFUND_ACK_V2')
        OR (paid_consent_id IS NOT NULL AND statement_version = 'FLAT_RATE_PAID_RECONSENT_V2'
            AND check_items->0->>'code' = 'FLAT_RECONSENT_RECURRING_V2'
            AND check_items->1->>'code' = 'FLAT_RECONSENT_REFUND_ACK_V2')),
    CHECK ((length(check_items->0->>'text') BETWEEN 1 AND 500
        AND check_items->0->>'sha256' = encode(sha256(convert_to(check_items->0->>'text','UTF8')),'hex')
        AND length(check_items->1->>'text') BETWEEN 1 AND 500
        AND check_items->1->>'sha256' = encode(sha256(convert_to(check_items->1->>'text','UTF8')),'hex')
        AND check_items->0->>'code' IS NOT NULL AND check_items->1->>'code' IS NOT NULL) IS TRUE)
);

CREATE UNIQUE INDEX ux_general_flat_rate_initial_ack
    ON billing_general_flat_rate_evidence(contract_id) WHERE paid_consent_id IS NULL;

CREATE FUNCTION billing_guard_general_flat_rate_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'general flat-rate evidence is immutable';
    END IF;
    IF NOT EXISTS (
        SELECT FROM billing_flat_rate_contract c
          JOIN subscription s ON s.id = NEW.subscription_id AND s.office_id = c.office_id
          JOIN terms_catalog t ON t.terms_code = c.terms_code
             AND t.terms_version = NEW.terms_version AND t.content_hash = NEW.terms_hash
         WHERE c.id = NEW.contract_id AND c.office_id = NEW.office_id
           AND c.kind = 'GENERAL_FIRST_PAID' AND c.monthly_amount_won = NEW.amount_limit
           AND ((NEW.paid_consent_id IS NULL
                 AND (c.confirmed_by_membership_id, c.confirmed_by_user_id, c.confirmed_at)
                   = (NEW.membership_id, NEW.user_id, NEW.acknowledged_at)
                 AND (c.terms_version, c.terms_content_hash, c.statement_version,
                      c.statement_text, c.statement_hash)
                   = (NEW.terms_version, NEW.terms_hash, NEW.statement_version,
                      NEW.statement_text, NEW.statement_hash))
             OR EXISTS (
                SELECT FROM billing_flat_rate_paid_consent pc
                  JOIN terms_agreement ta ON ta.id = pc.terms_agreement_id
                  JOIN billing_customer bc ON bc.office_id = pc.office_id
                 WHERE pc.id = NEW.paid_consent_id AND pc.contract_id = c.id
                   AND pc.office_id = c.office_id AND pc.subscription_id = s.id
                   AND bc.billing_key_registered_at = NEW.billing_key_registered_at
                   AND (pc.consented_by_membership_id, pc.consented_by_user_id, pc.recorded_at)
                       = (NEW.membership_id, NEW.user_id, NEW.acknowledged_at)
                   AND ta.terms_version = NEW.terms_version
                   AND (pc.statement_version, pc.statement_text, pc.statement_hash)
                       = (NEW.statement_version, NEW.statement_text, NEW.statement_hash)))
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'general flat-rate evidence does not match the approved records';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_general_flat_rate_evidence
BEFORE INSERT OR UPDATE OR DELETE ON billing_general_flat_rate_evidence
FOR EACH ROW EXECUTE FUNCTION billing_guard_general_flat_rate_evidence();

CREATE FUNCTION billing_require_general_flat_rate_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'billing_flat_rate_contract' THEN
        IF NEW.kind = 'GENERAL_FIRST_PAID' AND NOT EXISTS (
            SELECT FROM billing_general_flat_rate_evidence e
             WHERE e.contract_id = NEW.id AND e.paid_consent_id IS NULL
        ) THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'general flat-rate contract acknowledgement is required';
        END IF;
    ELSIF EXISTS (SELECT FROM billing_flat_rate_contract c
                   WHERE c.id = NEW.contract_id AND c.kind = 'GENERAL_FIRST_PAID') THEN
        IF NOT EXISTS (SELECT FROM billing_general_flat_rate_evidence e WHERE e.paid_consent_id = NEW.id) THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'general flat-rate paid acknowledgement is required';
        END IF;
    ELSIF NEW.statement_version IN ('FLAT_RATE_PAID_CONVERSION_V2', 'FLAT_RATE_PAID_RECONSENT_V2') THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'general flat-rate statement applies only to a general contract';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER billing_require_general_flat_rate_contract_evidence
AFTER INSERT ON billing_flat_rate_contract DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION billing_require_general_flat_rate_evidence();

CREATE CONSTRAINT TRIGGER billing_require_general_flat_rate_paid_evidence
AFTER INSERT ON billing_flat_rate_paid_consent DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION billing_require_general_flat_rate_evidence();

CREATE FUNCTION billing_flat_rate_ack_applies(checked_paid_consent uuid)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT FROM billing_flat_rate_paid_consent p
          JOIN billing_flat_rate_contract c ON c.id = p.contract_id AND c.office_id = p.office_id
         WHERE p.id = checked_paid_consent AND
           (c.kind <> 'GENERAL_FIRST_PAID' OR EXISTS (
               SELECT FROM billing_general_flat_rate_evidence e
                 JOIN billing_customer bc ON bc.office_id = e.office_id
                WHERE e.paid_consent_id = p.id AND e.office_id = p.office_id
                  AND bc.billing_key_encrypted IS NOT NULL
                  AND bc.billing_key_registered_at = e.billing_key_registered_at))
    )
$$;
