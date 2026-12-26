SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        IF EXISTS (
            SELECT FROM pg_catalog.pg_index
            WHERE indexrelid = to_regclass('public.ix_property_address_detail_key_trgm') AND NOT indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_property_address_detail_key_trgm is invalid; run build-v126.sql first';
        END IF;
        CREATE INDEX IF NOT EXISTS ix_property_address_detail_key_trgm
            ON public.property
            USING gin (lower(regexp_replace(coalesce(address_detail, ''), '\s+', '', 'g')) public.gin_trgm_ops);
    END IF;
END;
$$;
