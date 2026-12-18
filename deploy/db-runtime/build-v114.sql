SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.customer_role_index.v114', 0));

SELECT 'DROP INDEX CONCURRENTLY public.ix_customer_active_without_role_search'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_customer_active_without_role_search')
  AND indrelid = 'public.customer'::regclass AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_active_without_role_search ON public.customer USING gin (
    (lower(name)) public.gin_trgm_ops,
    (lower(coalesce(phone, ''))) public.gin_trgm_ops,
    (public.customer_phone_digit_pairs(phone)),
    (public.customer_phone_digit_pairs(secondary_phone))
) WHERE NOT has_role_relation AND deleted_at IS NULL;

SELECT pg_advisory_unlock(hashtextextended('sairo.customer_role_index.v114', 0));
