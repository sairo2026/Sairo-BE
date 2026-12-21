SET lock_timeout = '3s';
SET plan_cache_mode = force_custom_plan;
SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED;
SELECT pg_advisory_lock(hashtextextended('sairo.property_exact_rows.v109', 0));

DO $$
DECLARE
    cursor_id bigint;
    ids bigint[];
BEGIN
    LOOP
        SELECT array_agg(id ORDER BY id) INTO ids
        FROM (
            SELECT p.id FROM public.property p
            WHERE (cursor_id IS NULL OR p.id > cursor_id) AND p.deleted_at IS NULL
              AND NOT EXISTS (SELECT FROM public.property_exact_search_row r WHERE r.id = p.id)
            ORDER BY p.id LIMIT 500 FOR UPDATE OF p
        ) missing;
        EXIT WHEN ids IS NULL;

        INSERT INTO public.property_exact_search_row (id, office_id, name_folded, address_folded)
        SELECT p.id, p.office_id, lower(p.name), lower(coalesce(p.address, ''))
        FROM public.property p WHERE p.id = ANY(ids) AND p.deleted_at IS NULL
        ORDER BY p.office_id, p.id
        ON CONFLICT (id) DO NOTHING;

        cursor_id := ids[array_upper(ids, 1)];
        COMMIT;
        PERFORM pg_sleep(0.02);
    END LOOP;
END;
$$;

ANALYZE public.property_exact_search_row;
SELECT pg_advisory_unlock(hashtextextended('sairo.property_exact_rows.v109', 0));
