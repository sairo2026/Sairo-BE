-- 대량 입력 중 검색이 GIN 대기 목록을 길게 훑지 않도록 대기 목록 상한을 낮춘다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';

ALTER INDEX public.ix_customer_name_trgm SET (gin_pending_list_limit = 256);
ALTER INDEX public.ix_customer_phone_trgm SET (gin_pending_list_limit = 256);
ALTER INDEX public.ix_customer_phone_digits_trgm SET (gin_pending_list_limit = 256);
ALTER INDEX public.ix_customer_secondary_phone_digits_trgm SET (gin_pending_list_limit = 256);
ALTER INDEX public.ix_customer_phone_digit_pairs SET (gin_pending_list_limit = 256);
ALTER INDEX public.ix_customer_secondary_phone_digit_pairs SET (gin_pending_list_limit = 256);
ALTER INDEX public.ix_property_name_trgm SET (gin_pending_list_limit = 256);
ALTER INDEX public.ix_property_address_trgm SET (gin_pending_list_limit = 256);
