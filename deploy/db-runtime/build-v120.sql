-- 한 세션에서 V120 동시 색인 생성과 실패 후 재시도를 직렬화한다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.customer_exact_search_bits.v120', 0));

SELECT 'DROP INDEX CONCURRENTLY public.ix_customer_exact_search_bits_cover'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_customer_exact_search_bits_cover')
  AND indrelid = 'public.customer_exact_search_row'::regclass AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_exact_search_bits_cover
    ON public.customer_exact_search_row (office_id, archived, id) INCLUDE (name_folded, phone_digit_bits) WHERE NOT merged_member;

SELECT pg_advisory_unlock(hashtextextended('sairo.customer_exact_search_bits.v120', 0));
