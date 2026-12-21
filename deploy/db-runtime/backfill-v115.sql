-- 완료된 행에는 빈 배열을 포함한 실제 조각을 저장한다. NULL인 기존 고객만 다시 채운다.
DO $$
DECLARE
    cursor_id bigint;
BEGIN
    LOOP
        SET LOCAL lock_timeout = '3s';
        cursor_id := public.sairo_customer_exact_phone_pair_backfill(cursor_id, 1000);
        COMMIT;
        EXIT WHEN cursor_id IS NULL;
        PERFORM pg_sleep(0.025);
    END LOOP;
END;
$$;

VACUUM (ANALYZE) public.customer_exact_phone_pair;
