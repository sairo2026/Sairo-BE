-- 역할 OTHER 검색은 관계 없는 활성 고객을 사무소 기준으로 상한까지만 세어 사무소 규모를 판별한다.
-- 표시 열과 정렬 열이 없는 얇은 부분 색인으로 같은 건수를 적은 블록으로 읽는다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_customer_without_role_relation_count
            ON public.customer (office_id, id)
            WHERE NOT has_role_relation AND deleted_at IS NULL;
    END IF;
END;
$$;
