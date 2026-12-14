ALTER TABLE public.enterprise_quote
    ADD COLUMN customer_terms_copy_version VARCHAR(40),
    ADD CONSTRAINT ck_enterprise_quote_customer_terms_copy
        CHECK (customer_terms_copy_version IS NULL
            OR customer_terms_copy_version ~ '^[A-Z][A-Z0-9_]{0,39}$'),
    ADD CONSTRAINT uq_enterprise_quote_accepted_terms
        UNIQUE (id, customer_terms_copy_version, accepted_at);

CREATE TABLE public.enterprise_quote_acceptance_evidence (
    quote_id BIGINT PRIMARY KEY,
    terms_copy_version VARCHAR(40) NOT NULL,
    terms_hash CHAR(64) NOT NULL CHECK (terms_hash ~ '^[a-f0-9]{64}$'),
    service_scope_confirmed BOOLEAN NOT NULL CHECK (service_scope_confirmed),
    refund_terms_acknowledged BOOLEAN NOT NULL CHECK (refund_terms_acknowledged),
    acknowledged_at TIMESTAMPTZ NOT NULL,
    lead_decision_version BIGINT NOT NULL CHECK (lead_decision_version > 0),
    FOREIGN KEY (quote_id, terms_copy_version, acknowledged_at)
        REFERENCES public.enterprise_quote (id, customer_terms_copy_version, accepted_at)
);

CREATE FUNCTION public.reject_enterprise_quote_acceptance_evidence_mutation()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, public
AS $$
BEGIN
    RAISE EXCEPTION 'enterprise quote acceptance evidence is append-only';
END;
$$;

CREATE TRIGGER enterprise_quote_acceptance_evidence_append_only
BEFORE UPDATE ON public.enterprise_quote_acceptance_evidence
FOR EACH ROW EXECUTE FUNCTION public.reject_enterprise_quote_acceptance_evidence_mutation();

COMMENT ON COLUMN public.enterprise_quote.customer_terms_copy_version IS
    '고객 표시·견적 수락용 확인 문구 버전. 도입 전 견적에는 비어 있으며 신규 발행만 적용한다.';
COMMENT ON TABLE public.enterprise_quote_acceptance_evidence IS
    '검증된 조회키로 문의에 연결된 견적의 서버 표시 조건과 두 확인 항목을 요청이 확인한 기록. 기존 수락을 보충하지 않는다.';
COMMENT ON COLUMN public.enterprise_quote_acceptance_evidence.quote_id IS
    '실제로 수락한 견적과 그 문의의 연결 키. 조회키 원문과 해시는 저장하지 않는다.';
COMMENT ON COLUMN public.enterprise_quote_acceptance_evidence.terms_copy_version IS
    '서버가 표시한 견적 확인 문구와 체크 항목 버전';
COMMENT ON COLUMN public.enterprise_quote_acceptance_evidence.terms_hash IS
    '서버가 표시한 견적 조건과 확인 항목의 정규화 SHA-256. 입력 본문은 보관하지 않는다.';
COMMENT ON COLUMN public.enterprise_quote_acceptance_evidence.service_scope_confirmed IS
    '수락 요청의 SERVICE_SCOPE_CONFIRMED 확인 값';
COMMENT ON COLUMN public.enterprise_quote_acceptance_evidence.refund_terms_acknowledged IS
    '수락 요청의 REFUND_TERMS_ACKNOWLEDGED 확인 값';
COMMENT ON COLUMN public.enterprise_quote_acceptance_evidence.acknowledged_at IS
    '서버가 두 확인 항목과 해시·버전을 확인하고 견적을 수락한 시각. 실제 사람이 읽었다는 증거는 아니다.';
COMMENT ON COLUMN public.enterprise_quote_acceptance_evidence.lead_decision_version IS
    '같은 요청 재시도 시 같은 결과를 돌려주기 위한 수락 시점의 문의 버전';
