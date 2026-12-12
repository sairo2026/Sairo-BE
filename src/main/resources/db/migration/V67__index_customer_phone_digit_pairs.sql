-- 두 자리 숫자 검색도 기존 정규화 연락처의 부분 문자열 의미를 보존한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';

CREATE FUNCTION public.customer_phone_digit_pairs(raw_phone text)
RETURNS smallint[]
LANGUAGE sql
IMMUTABLE PARALLEL SAFE
SET search_path = pg_catalog
AS $$
    SELECT ARRAY(
        SELECT DISTINCT substring(digits, position, 2)::smallint
        FROM generate_series(1, length(digits) - 1) AS positions(position)
        WHERE substring(digits, position, 2) ~ '^[0-9]{2}$'
    )
    FROM (SELECT regexp_replace(COALESCE(raw_phone, ''), '\D', '', 'g') AS digits) AS normalized;
$$;

CREATE INDEX ix_customer_phone_digit_pairs
    ON public.customer USING gin (public.customer_phone_digit_pairs(phone));

CREATE INDEX ix_customer_secondary_phone_digit_pairs
    ON public.customer USING gin (public.customer_phone_digit_pairs(secondary_phone));
