CREATE FUNCTION billing_guard_issued_invoice_terms() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF ROW(NEW.office_id, NEW.invoice_kind, NEW.subscription_id, NEW.billing_period_start,
           NEW.billing_period_end, NEW.amount, NEW.member_count_snapshot, NEW.unit_price_snapshot,
           NEW.vat_included_amount, NEW.price_version, NEW.consent_version,
           NEW.consent_amount_limit, NEW.consented_at, NEW.purchase_consent_id, NEW.due_at)
       IS DISTINCT FROM
       ROW(OLD.office_id, OLD.invoice_kind, OLD.subscription_id, OLD.billing_period_start,
           OLD.billing_period_end, OLD.amount, OLD.member_count_snapshot, OLD.unit_price_snapshot,
           OLD.vat_included_amount, OLD.price_version, OLD.consent_version,
           OLD.consent_amount_limit, OLD.consented_at, OLD.purchase_consent_id, OLD.due_at) THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'issued invoice terms are immutable';
    END IF;
    IF (OLD.supply_amount IS NOT NULL OR OLD.vat_amount IS NOT NULL OR OLD.vat_rate_bp_snapshot IS NOT NULL)
       AND ROW(NEW.supply_amount, NEW.vat_amount, NEW.vat_rate_bp_snapshot)
           IS DISTINCT FROM ROW(OLD.supply_amount, OLD.vat_amount, OLD.vat_rate_bp_snapshot) THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'recorded invoice tax split is immutable';
    END IF;
    IF OLD.supplier_info_version IS NOT NULL
       AND NEW.supplier_info_version IS DISTINCT FROM OLD.supplier_info_version THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'recorded invoice supplier version is immutable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_guard_issued_invoice_terms
BEFORE UPDATE ON billing_invoice
FOR EACH ROW EXECUTE FUNCTION billing_guard_issued_invoice_terms();

COMMENT ON FUNCTION billing_guard_issued_invoice_terms() IS '발행된 청구서의 청구 조건(사무소, 종류, 구독, 청구 기간, 금액, 인원·단가 스냅샷, 부가세 포함 금액, 가격·동의 버전, 동의 한도·시각, 구매 동의, 납부 기한)을 바꾸는 UPDATE를 거부한다. 결제 상태, 결제 시각, 재시도 예정, 환불 상태처럼 처리 결과를 기록하는 컬럼만 바뀔 수 있다. 공급가액·부가세 분리와 공급자 정보 버전은 비어 있을 때 한 번만 채울 수 있다';
COMMENT ON TRIGGER billing_guard_issued_invoice_terms ON billing_invoice IS '청구서 UPDATE마다 청구 조건 불변을 검사한다. 엔티티의 수정 불가 표시와 별개로 DB에서도 금액 변경을 막는다';
COMMENT ON TABLE billing_invoice IS '청구서다. 발행한 뒤에는 청구 조건과 금액을 바꿀 수 없고 상태, 결제 시각, 재시도 예정만 처리 결과에 따라 바뀐다. member_count_snapshot은 청구 시점의 과금 인원이다. 활성·정상접근 구성원 수를 세며 대표를 포함한다. 대기, 초대, 소속해제, 접근정지, 계정없는 고용인은 제외한다. 일회성(ONE_TIME) 청구서는 기업 견적 수락 때 만들며 구독이 없어 subscription_id, billing_period_start, consent_version, purchase_consent_id가 NULL이다. 이 경우 member_count_snapshot, price_version, consent_amount_limit, consented_at에는 수락한 견적의 값을 넣는다. 환불 완료 금액은 COMPLETED 환불 신청의 refund_amount 합계로 계산하고 환불 가능 금액은 amount에서 그 합계를 뺀 값으로 계산하며 별도 컬럼을 두지 않는다. 보관 기간이 지나도 세금 증빙 기록이 이 청구서를 참조하는 동안은 지우지 않고 증빙 기록의 보관이 끝난 뒤 지운다. 기업도입 견적이 이 청구서를 연결했으면 청구서를 지우기 전에 견적의 청구서 연결만 NULL로 바꾼다';
