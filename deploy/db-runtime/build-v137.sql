\set ON_ERROR_STOP on
-- V137이 배포에서 미룬 일을 한다. 이미 끝난 일은 건너뛰고 무효 색인은 지운 뒤 다시 만든다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_bundle.v137', 0));

ALTER TABLE public.customer_demand_condition
    VALIDATE CONSTRAINT ck_customer_demand_condition_end;
ALTER TABLE public.property VALIDATE CONSTRAINT ck_property_area_source;

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN ('ix_property_building_name_trgm',
                    'ix_property_offer_property_status')
  AND c.relnamespace = 'public'::regnamespace
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_building_name_trgm
    ON public.property USING gin (lower((building_name)::text) public.gin_trgm_ops) WHERE (building_name IS NOT NULL);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_offer_property_status
    ON public.property_offer USING btree (property_id, status);

SELECT pg_advisory_unlock(hashtextextended('sairo.property_bundle.v137', 0));
