\set ON_ERROR_STOP on
-- V138이 배포에서 미룬 일을 한다. 이미 끝난 일은 건너뛰고 무효 색인은 지운 뒤 다시 만든다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_bundle.v138', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN ('ix_customer_consultation_revision_consultation')
  AND c.relnamespace = 'public'::regnamespace
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_consultation_revision_consultation
    ON public.customer_consultation_revision USING btree (consultation_id);

SELECT pg_advisory_unlock(hashtextextended('sairo.property_bundle.v138', 0));
