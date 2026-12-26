SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_address_detail_search.v126', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname = 'ix_property_address_detail_key_trgm'
  AND c.relnamespace = 'public'::regnamespace
  AND i.indrelid = 'public.property'::regclass
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_address_detail_key_trgm
    ON public.property
    USING gin (lower(regexp_replace(coalesce(address_detail, ''), '\s+', '', 'g')) public.gin_trgm_ops);

SELECT pg_advisory_unlock(hashtextextended('sairo.property_address_detail_search.v126', 0));
