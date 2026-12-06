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

ALTER TABLE billing_launch_promotion_enrollment ALTER COLUMN free_months SET DEFAULT 0;

CREATE OR REPLACE FUNCTION billing_guard_launch_enrollment_policy_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    selected_revision bigint;
    selected_months integer;
BEGIN
    IF TG_OP = 'INSERT' THEN
        PERFORM pg_advisory_xact_lock(hashtextextended('billing:launch-policy', 0));
        IF NEW.offer IN ('INTERVIEW', 'OUTREACH') THEN
            NEW.free_months := CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END;
        ELSIF NEW.offer = 'GENERAL' THEN
            SELECT p.id, p.free_months INTO selected_revision, selected_months
              FROM billing_launch_promotion_policy_revision p
             WHERE p.approved_at IS NOT NULL
               AND CASE WHEN p.proposed_by_operator_id IS NULL THEN p.effective_at ELSE greatest(p.effective_at, p.approved_at) END <= NEW.joined_at
             ORDER BY CASE WHEN p.proposed_by_operator_id IS NULL THEN p.effective_at ELSE greatest(p.effective_at, p.approved_at) END DESC, p.id DESC LIMIT 1;
            IF NEW.policy_revision_id IS NULL AND NEW.free_months = 0 THEN
                NEW.policy_revision_id := selected_revision;
                NEW.free_months := selected_months;
            END IF;
            IF selected_revision IS NULL OR NEW.policy_revision_id IS DISTINCT FROM selected_revision
               OR NEW.free_months <> selected_months OR NOT EXISTS (
                   SELECT FROM billing_launch_promotion_policy_revision p WHERE p.id = selected_revision
                     AND p.action IN ('SCHEDULE', 'RESUME', 'EXTEND')
                     AND (NEW.joined_at AT TIME ZONE 'Asia/Seoul')::date
                         BETWEEN p.joined_from AND p.joined_through
                     AND (p.capacity IS NULL OR (
                         SELECT count(*) FROM billing_launch_promotion_enrollment x
                          WHERE x.policy_revision_id = p.id AND x.offer = 'GENERAL') < p.capacity)) THEN
                RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'general enrollment requires an approved effective policy';
            END IF;
        ELSIF NEW.free_months <> 0 THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'ineligible enrollment cannot have free months';
        END IF;
    ELSIF TG_OP = 'UPDATE' THEN
        IF NEW.policy_revision_id IS DISTINCT FROM OLD.policy_revision_id
           OR (NEW.offer = OLD.offer AND NEW.free_months <> OLD.free_months)
           OR (NEW.offer <> OLD.offer AND NEW.free_months <> OLD.free_months
               AND NEW.free_months <> CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END) THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'enrollment policy snapshot is immutable';
        END IF;
        IF NEW.offer <> OLD.offer THEN
            NEW.free_months := CASE WHEN NEW.offer = 'INTERVIEW' THEN 6 ELSE 3 END;
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

COMMENT ON COLUMN billing_launch_promotion_enrollment.free_months IS '첫 자격 판단 때 정한 무료 개월 수의 스냅샷이다. 이후 정책 변경으로 바뀌지 않는다. 기본값 0은 이 컬럼을 모르는 이전 앱의 기록을 위한 것으로, 대상 없음은 0 그대로, 인터뷰·발굴 대상은 6·3개월로, 일반 혜택은 기록 시점에 효력 있는 승인 정책의 개정과 개월 수로 채우고 맞는 정책이 없으면 기록을 거부한다';
COMMENT ON FUNCTION billing_guard_launch_enrollment_policy_snapshot() IS '출시 혜택 기록의 정책 개정과 무료 개월 수 스냅샷을 정하고 이후 변경을 막는다. 일반 혜택은 기록 시점에 효력 있는 승인 개정과 가입 기간·정원을 확인하며, 정책 개정과 개월 수를 모두 생략한 이전 앱의 기록에는 그 개정을 채운다';

CREATE OR REPLACE FUNCTION billing_guard_billing_key_provenance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.billing_key_encrypted IS NOT NULL
       AND NEW.billing_key_encrypted IS DISTINCT FROM OLD.billing_key_encrypted
       AND NEW.billing_key_pg_environment = 'UNKNOWN' THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = 'a replacement billing key requires a known provenance';
    END IF;
    IF (NEW.billing_key_pg_environment, NEW.billing_key_pg_merchant_id, NEW.billing_key_pg_credential_ref)
        IS NOT DISTINCT FROM
       (OLD.billing_key_pg_environment, OLD.billing_key_pg_merchant_id, OLD.billing_key_pg_credential_ref) THEN
        RETURN NEW;
    END IF;
    IF NEW.billing_key_encrypted IS NOT DISTINCT FROM OLD.billing_key_encrypted THEN
        RAISE EXCEPTION USING ERRCODE = '55000',
            MESSAGE = 'billing key provenance is immutable for the same billing key';
    END IF;
    RETURN NEW;
END;
$$;

COMMENT ON FUNCTION billing_guard_billing_key_provenance() IS '빌링키를 새로 넣거나 바꿀 때는 출처(TEST·LIVE와 자격증명)를 반드시 함께 기록하게 하고, 같은 키의 출처는 바꾸지 못하게 한다. 출처를 기록하기 전에 등록된 UNKNOWN 키 행도 키를 그대로 둔 다른 컬럼 변경과 키 삭제는 허용한다';
