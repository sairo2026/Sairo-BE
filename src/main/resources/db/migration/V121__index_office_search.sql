SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_office_search_name_trgm
            ON public.office USING gin (lower(name) public.gin_trgm_ops)
            WHERE closed_at IS NULL;
        CREATE INDEX ix_office_search_address_trgm
            ON public.office USING gin (lower(address) public.gin_trgm_ops)
            WHERE closed_at IS NULL;
        CREATE INDEX ix_office_search_authority_trgm
            ON public.office USING gin (lower(registration_authority) public.gin_trgm_ops)
            WHERE closed_at IS NULL;
        CREATE INDEX ix_office_search_business_number
            ON public.office (business_registration_number)
            WHERE closed_at IS NULL;
        CREATE INDEX ix_office_search_license_number
            ON public.office (real_estate_license_number)
            WHERE closed_at IS NULL;
    END IF;
END;
$$;
