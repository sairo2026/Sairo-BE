-- 매물 검색이 최신 매물마다 소유·점유 연결의 고객 번호를 읽을 때 표 행을 건너뛰고 색인에서 끝내게 한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_property_owner_occupant_property_cover
            ON public.property_owner_occupant (property_id) INCLUDE (office_id, customer_id);
    END IF;
END;
$$;
