SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

ALTER TABLE public.property_photo
    ADD COLUMN thumbnail_object_key varchar(500),
    ADD COLUMN thumbnail_unavailable_at timestamptz;

COMMENT ON COLUMN public.property_photo.thumbnail_object_key IS '목록용 작은 그림의 스토리지 객체 키. 아직 만들지 않았으면 비어 있다.';
COMMENT ON COLUMN public.property_photo.thumbnail_unavailable_at IS '작은 그림을 만들 수 없는 사진으로 판정한 일시';

DO $$
DECLARE
    existing oid := to_regclass('public.ix_property_photo_property_order');
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        IF existing IS NULL THEN
            CREATE INDEX ix_property_photo_property_order
                ON public.property_photo USING btree (property_id, sort_order, id);
        ELSIF NOT EXISTS (
            SELECT FROM pg_catalog.pg_index i
            WHERE i.indexrelid = existing
              AND i.indrelid = 'public.property_photo'::regclass
              AND i.indisvalid AND i.indisready
              AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_property_photo_property_order'
                  || ' ON public.property_photo USING btree (property_id, sort_order, id)'
        ) THEN
            RAISE EXCEPTION 'ix_property_photo_property_order is invalid or has an unexpected definition';
        END IF;
    END IF;
END;
$$;
