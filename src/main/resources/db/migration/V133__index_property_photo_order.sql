SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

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
