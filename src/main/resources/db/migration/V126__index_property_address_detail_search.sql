SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        IF to_regclass('public.ix_property_address_detail_key_trgm') IS NOT NULL THEN
            IF NOT EXISTS (
                SELECT FROM pg_catalog.pg_index
                WHERE indexrelid = to_regclass('public.ix_property_address_detail_key_trgm')
                  AND indrelid = 'public.property'::regclass
                  AND indisvalid
            ) THEN
                RAISE EXCEPTION 'ix_property_address_detail_key_trgm is invalid; run build-v126.sql first';
            END IF;
        ELSE
            CREATE INDEX ix_property_address_detail_key_trgm
                ON public.property
                USING gin (lower(regexp_replace(coalesce(address_detail, ''), '\s+', '', 'g')) public.gin_trgm_ops);
        END IF;
    END IF;
END;
$$;
