SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
DECLARE
    existing oid := to_regclass('public.ix_customer_consultation_revision_consultation');
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        IF existing IS NULL THEN
            CREATE INDEX ix_customer_consultation_revision_consultation
                ON public.customer_consultation_revision USING btree (consultation_id);
        ELSIF NOT EXISTS (
            SELECT FROM pg_catalog.pg_index i
            WHERE i.indexrelid = existing
              AND i.indrelid = 'public.customer_consultation_revision'::regclass
              AND i.indisvalid AND i.indisready
              AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_customer_consultation_revision_consultation'
                  || ' ON public.customer_consultation_revision USING btree (consultation_id)'
        ) THEN
            RAISE EXCEPTION 'ix_customer_consultation_revision_consultation is invalid or has an unexpected definition';
        END IF;
    END IF;
END;
$$;
