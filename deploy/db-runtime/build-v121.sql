SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.office_search.v121', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN (
        'ix_office_search_name_trgm', 'ix_office_search_address_trgm',
        'ix_office_search_authority_trgm', 'ix_office_search_business_number',
        'ix_office_search_license_number')
  AND c.relnamespace = 'public'::regnamespace
  AND i.indrelid = 'public.office'::regclass
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_office_search_name_trgm
    ON public.office USING gin (lower(name) public.gin_trgm_ops)
    WHERE closed_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_office_search_address_trgm
    ON public.office USING gin (lower(address) public.gin_trgm_ops)
    WHERE closed_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_office_search_authority_trgm
    ON public.office USING gin (lower(registration_authority) public.gin_trgm_ops)
    WHERE closed_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_office_search_business_number
    ON public.office (business_registration_number)
    WHERE closed_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_office_search_license_number
    ON public.office (real_estate_license_number)
    WHERE closed_at IS NULL;

SELECT pg_advisory_unlock(hashtextextended('sairo.office_search.v121', 0));
