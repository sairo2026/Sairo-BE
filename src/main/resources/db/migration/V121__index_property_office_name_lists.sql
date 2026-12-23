-- 매물 목록의 이름순 정렬은 사무소 단위로 정렬 색인을 따라 첫 쪽과 깊은 쪽을 짧게 읽는다.
-- 활성 행과 보관 행을 각각 부분 색인으로 두고, 내림차순은 같은 색인을 거꾸로 읽으며 증분 정렬로 처리한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_property_office_name_active
            ON public.property (office_id, name, id DESC)
            WHERE deleted_at IS NULL;
        CREATE INDEX ix_property_office_name_archived
            ON public.property (office_id, name, id DESC)
            WHERE deleted_at IS NOT NULL;
    END IF;
END;
$$;
