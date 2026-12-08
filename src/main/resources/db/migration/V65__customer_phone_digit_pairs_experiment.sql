-- 후보 성능 시험 전용이다. 운영 마이그레이션 버전과 온라인 적용 방식은 출시 후보 확정 때 정한다.
CREATE FUNCTION customer_phone_digit_pairs(raw_phone text)
RETURNS smallint[]
LANGUAGE sql
IMMUTABLE PARALLEL SAFE
SET search_path = pg_catalog
AS $$
    SELECT COALESCE(ARRAY(
        SELECT DISTINCT substring(digits, position, 2)::smallint
        FROM generate_series(1, length(digits) - 1) AS positions(position)
    ), '{}'::smallint[])
    FROM (SELECT regexp_replace(COALESCE(raw_phone, ''), '\D', '', 'g') AS digits) AS normalized;
$$;

CREATE INDEX ix_customer_phone_digit_pairs
    ON customer USING gin (customer_phone_digit_pairs(phone));
CREATE INDEX ix_customer_secondary_phone_digit_pairs
    ON customer USING gin (customer_phone_digit_pairs(secondary_phone));
