SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.customer_search_indexes', 0));

SELECT :'index_version' = '103' AS build_v103,
       :'index_version' = '107' AS build_v107,
       :'index_version' = '109' AS build_v109,
       :'index_version' = '111' AS build_v111
\gset

\if :build_v103
SELECT 'DROP INDEX CONCURRENTLY public.ix_customer_office_visible_cover'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_customer_office_visible_cover')
  AND indrelid = 'public.customer'::regclass AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_visible_cover
    ON public.customer (office_id, id)
    INCLUDE (name, phone, secondary_phone)
    WHERE deleted_at IS NULL;
\endif

\if :build_v107
SELECT 'DROP INDEX CONCURRENTLY public.ix_customer_office_name_contact_key'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_customer_office_name_contact_key')
  AND indrelid = 'public.customer'::regclass AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_name_contact_key
    ON public.customer (
        office_id,
        (lower(regexp_replace(name, '\s+', '', 'g'))),
        (regexp_replace(coalesce(phone, ''), '\D', '', 'g')),
        (regexp_replace(coalesce(secondary_phone, ''), '\D', '', 'g')));
\endif

\if :build_v109
SELECT 'DROP INDEX CONCURRENTLY public.ix_customer_office_active_name_id'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_customer_office_active_name_id')
  AND indrelid = 'public.customer'::regclass AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_active_name_id
    ON public.customer (office_id, (lower(regexp_replace(name, '\s+', '', 'g'))), id)
    INCLUDE (phone, secondary_phone) WHERE deleted_at IS NULL;
\endif

\if :build_v111
SELECT 'DROP INDEX CONCURRENTLY public.ix_customer_office_name_secondary_contact_key'
FROM pg_index
WHERE indexrelid = to_regclass('public.ix_customer_office_name_secondary_contact_key')
  AND indrelid = 'public.customer'::regclass AND NOT indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_office_name_secondary_contact_key
    ON public.customer (
        office_id,
        (lower(regexp_replace(name, '\s+', '', 'g'))),
        (regexp_replace(coalesce(secondary_phone, ''), '\D', '', 'g')));
\endif

SELECT pg_advisory_unlock(hashtextextended('sairo.customer_search_indexes', 0));
