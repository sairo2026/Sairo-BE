\set ON_ERROR_STOP on
-- V136이 배포에서 미룬 일을 한다. 이미 끝난 일은 건너뛰고 무효 색인은 지운 뒤 다시 만든다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_bundle.v136', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN ('ix_property_office_name_active',
                    'ix_property_office_name_archived',
                    'ix_property_office_building_key')
  AND c.relnamespace = 'public'::regnamespace
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_active
    ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_archived
    ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_building_key
    ON public.property USING btree (office_id, lower(regexp_replace(regexp_replace((COALESCE(address, ''::character varying))::text, '\s+'::text, ' '::text, 'g'::text), '(?<![0-9]) | (?![0-9])'::text, ''::text, 'g'::text)), id DESC) WHERE (deleted_at IS NULL);

SELECT pg_advisory_unlock(hashtextextended('sairo.property_bundle.v136', 0));
