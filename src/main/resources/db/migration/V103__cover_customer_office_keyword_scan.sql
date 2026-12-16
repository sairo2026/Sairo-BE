-- 고객 키워드 조회와 건수 확인이 표 전체 대신 사무소의 미삭제 고객 색인 구간만 읽는다.
-- 큰 사무소의 행이 표 뒤쪽에 몰려 있어도 앞쪽 빈 블록과 다른 사무소 블록을 읽지 않는다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '60s';

CREATE INDEX ix_customer_office_visible_cover
    ON public.customer (office_id, id)
    INCLUDE (name, phone, secondary_phone)
    WHERE deleted_at IS NULL;
