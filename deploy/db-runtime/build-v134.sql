\set ON_ERROR_STOP on
-- V134이 배포에서 미룬 일을 한다. 이미 끝난 일은 건너뛰고 무효 색인은 지운 뒤 다시 만든다.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_bundle.v134', 0));

-- 새 쓰기는 트리거가 office_id를 채운다. 이미 있던 행만 나눠 채운다.
DO $$
DECLARE
    filled bigint;
BEGIN
    LOOP
        UPDATE public.customer_demand_condition d
        SET office_id = c.office_id
        FROM public.customer c
        WHERE c.id = d.customer_id
          AND d.id IN (
              SELECT id FROM public.customer_demand_condition
              WHERE office_id IS NULL ORDER BY id LIMIT 1000);
        GET DIAGNOSTICS filled = ROW_COUNT;
        COMMIT;
        EXIT WHEN filled = 0;
    END LOOP;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN ('ix_customer_demand_condition_office_recent',
                    'ix_customer_demand_region_condition',
                    'ix_property_office_listed_updated')
  AND c.relnamespace = 'public'::regnamespace
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_demand_condition_office_recent
    ON public.customer_demand_condition USING btree (office_id, id DESC);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_demand_region_condition
    ON public.customer_demand_region USING btree (demand_condition_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_listed_updated
    ON public.property USING btree (office_id, updated_at DESC, id DESC) WHERE ((deleted_at IS NULL) AND ((registration_stage)::text = 'ACTIVE'::text));

ANALYZE public.customer_demand_condition;

SELECT pg_advisory_unlock(hashtextextended('sairo.property_bundle.v134', 0));
