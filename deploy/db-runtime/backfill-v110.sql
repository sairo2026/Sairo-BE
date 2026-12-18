SET lock_timeout = '3s';
SET plan_cache_mode = force_custom_plan;
SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED;
SELECT pg_advisory_lock(hashtextextended('sairo.customer_exact_rows.v110', 0));

DO $$
DECLARE
    cursor_id bigint;
    ids bigint[];
BEGIN
    LOOP
        SELECT array_agg(id ORDER BY id) INTO ids
        FROM (
            SELECT c.id FROM public.customer c
            WHERE (cursor_id IS NULL OR c.id > cursor_id)
              AND NOT EXISTS (SELECT FROM public.customer_exact_search_row r WHERE r.id = c.id)
            ORDER BY c.id LIMIT 500 FOR UPDATE OF c
        ) missing;
        EXIT WHEN ids IS NULL;

        INSERT INTO public.customer_exact_search_row
            (id, office_id, archived, name_folded, phone_digit_bits)
        SELECT c.id, c.office_id, c.deleted_at IS NOT NULL, lower(c.name),
               public.sairo_exact_customer_phone_bits(coalesce(c.phone, '') || coalesce(c.secondary_phone, ''))
        FROM public.customer c WHERE c.id = ANY(ids)
        ORDER BY c.office_id, c.id
        ON CONFLICT (id) DO NOTHING;

        cursor_id := ids[array_upper(ids, 1)];
        COMMIT;
        PERFORM pg_sleep(0.02);
    END LOOP;
END;
$$;

ANALYZE public.customer_exact_search_row;
SELECT pg_advisory_unlock(hashtextextended('sairo.customer_exact_rows.v110', 0));
