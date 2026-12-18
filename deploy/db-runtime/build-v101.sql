SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.customer_role_index.v101', 0));

SELECT 'DROP INDEX CONCURRENTLY public.ix_customer_without_role_relation'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_customer_without_role_relation')
  AND indrelid = 'public.customer'::regclass AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_without_role_relation
    ON public.customer (office_id, updated_at DESC, id DESC)
    INCLUDE (name, phone, secondary_phone)
    WHERE NOT has_role_relation AND deleted_at IS NULL;

ANALYZE public.customer;
SELECT pg_advisory_unlock(hashtextextended('sairo.customer_role_index.v101', 0));
