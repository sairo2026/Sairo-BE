-- 토스 빌링키 발급 응답의 card.number는 40482552****159*처럼 끝 네 자리 가운데 일부도 가려서 준다.
-- 가림표를 버리고 숫자만 모으면 다른 자리 숫자가 끝자리로 들어가므로 끝 네 자리를 가림표까지 그대로 저장한다.
-- 숫자와 가림표 *만 허용하고 숫자가 하나 이상 있어야 한다. 이미 저장된 값은 원래 마스킹 번호가 없어 바로잡을 수 없으므로 이 파일에서 바꾸지 않는다.
ALTER TABLE billing_customer DROP CONSTRAINT billing_customer_card_last4_check;
ALTER TABLE billing_customer
    ADD CONSTRAINT billing_customer_card_last4_check
        CHECK (card_last4 ~ '^[0-9*]{4}$' AND card_last4 ~ '[0-9]');
COMMENT ON COLUMN billing_customer.card_last4 IS '토스 빌링키 발급 응답의 마스킹 번호에서 끝 4자리를 가림표 *까지 그대로 저장한다. 카드 원문은 저장하지 않는다. 선택 값이다';
