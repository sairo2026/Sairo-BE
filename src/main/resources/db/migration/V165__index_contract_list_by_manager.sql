SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
DECLARE
    expected constant text := 'CREATE INDEX ix_contract_list_manager_created ON public.contract'
        || ' USING btree (office_id, managing_membership_id, created_at DESC, id DESC)';
    existing oid := to_regclass('public.ix_contract_list_manager_created');
    deferred boolean := current_setting('sairo.defer_customer_phone_pair_backfill', true)
                        IS NOT DISTINCT FROM 'on';
BEGIN
    IF existing IS NULL THEN
        IF NOT deferred THEN
            EXECUTE expected;
        END IF;
    ELSIF NOT EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indexrelid = existing
          AND pg_get_indexdef(i.indexrelid) = expected
          AND i.indislive AND (deferred OR (i.indisvalid AND i.indisready))
    ) THEN
        RAISE EXCEPTION 'V165 ix_contract_list_manager_created is invalid or has an unexpected definition';
    END IF;
END $$;
