SET lock_timeout = '3s';
SET plan_cache_mode = force_custom_plan;
SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED;
SELECT pg_advisory_lock(hashtextextended('sairo.customer_role_relations.v101', 0));

DO $$
DECLARE
    cursor_id bigint;
    through_id bigint;
    locked_ids bigint[];
BEGIN
    LOOP
        SELECT max(id) INTO through_id
        FROM (
            SELECT id FROM public.customer
            WHERE cursor_id IS NULL OR id > cursor_id
            ORDER BY id LIMIT 1000
        ) page;
        EXIT WHEN through_id IS NULL;

        SELECT array_agg(id) INTO locked_ids
        FROM (
            SELECT c.id
            FROM public.customer c
            WHERE (cursor_id IS NULL OR c.id > cursor_id) AND c.id <= through_id
              AND c.has_role_relation IS DISTINCT FROM (
                  EXISTS (SELECT FROM public.customer_demand_condition d WHERE d.customer_id = c.id
                          AND to_jsonb(d) ->> 'deleted_at' IS NULL)
                  OR EXISTS (SELECT FROM public.property_owner_occupant o WHERE o.customer_id = c.id))
            ORDER BY c.id FOR NO KEY UPDATE
        ) locked;

        -- 관계를 변경하는 트리거와 같은 고객 행을 잠근 뒤 새 스냅샷에서 다시 검사한다.
        WITH observed AS MATERIALIZED (
            SELECT id, EXISTS (SELECT FROM public.customer_demand_condition d WHERE d.customer_id = c.id
                               AND to_jsonb(d) ->> 'deleted_at' IS NULL)
                    OR EXISTS (SELECT FROM public.property_owner_occupant o WHERE o.customer_id = c.id) AS related
            FROM public.customer c
            WHERE id = ANY(locked_ids)
        )
        UPDATE public.customer c
        SET has_role_relation = observed.related
        FROM observed
        WHERE c.id = observed.id AND c.has_role_relation IS DISTINCT FROM observed.related;

        cursor_id := through_id;
        COMMIT;
    END LOOP;
END;
$$;

SELECT pg_advisory_unlock(hashtextextended('sairo.customer_role_relations.v101', 0));
