-- V68은 색인만 추가하므로 런타임에 새 권한을 부여하지 않는다.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '68'
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_index
        WHERE indisvalid AND indisready
          AND indrelid = 'public.contract'::regclass
          AND indexrelid = to_regclass('public.ix_contract_signed_property_lease_end')
    ) THEN
        RAISE EXCEPTION 'V68 signed lease end index is missing or invalid';
    END IF;
END;
$$;
