-- 한 자리 정확 건수가 이름과 전화 숫자 비트만 색인에서 읽을 수 있게 한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_customer_exact_search_bits_cover
            ON public.customer_exact_search_row (office_id, archived, id)
            INCLUDE (name_folded, phone_digit_bits) WHERE NOT merged_member;
    END IF;
END;
$$;
