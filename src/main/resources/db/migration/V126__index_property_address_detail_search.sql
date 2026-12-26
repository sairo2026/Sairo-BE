SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_property_address_detail_key_trgm
            ON public.property
            USING gin (lower(regexp_replace(coalesce(address_detail, ''), '\s+', '', 'g')) public.gin_trgm_ops);
    END IF;
END;
$$;
