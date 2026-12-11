-- 목록과 상세에서 현재 페이지의 매물에 연결된 계약상 임대 만기만 읽는다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';

CREATE INDEX ix_contract_signed_property_lease_end
    ON public.contract (property_id, lease_end_date DESC)
    WHERE contract_status = 'SIGNED' AND deal_type <> 'SALE' AND lease_end_date IS NOT NULL;
