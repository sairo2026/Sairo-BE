-- 다른 사무소의 같은 글자 조각 일치 행을 읽지 않도록 사무소 번호를 3글자 조각 색인의 앞 열로 둔다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';

CREATE EXTENSION IF NOT EXISTS btree_gin;

CREATE INDEX ix_property_office_name_trgm
    ON public.property USING gin (office_id, (lower(name)) gin_trgm_ops);
CREATE INDEX ix_property_office_address_trgm
    ON public.property USING gin (office_id, (lower(coalesce(address, ''))) gin_trgm_ops);

DROP INDEX public.ix_property_name_trgm;
DROP INDEX public.ix_property_address_trgm;

COMMENT ON INDEX public.ix_property_office_name_trgm IS '사무소 안의 매물명 부분 문자열 검색을 위한 사무소별 3글자 조각 인덱스다';
COMMENT ON INDEX public.ix_property_office_address_trgm IS '사무소 안의 주소 부분 문자열 검색을 위한 사무소별 3글자 조각 인덱스다';
