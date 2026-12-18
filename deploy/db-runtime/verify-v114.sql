SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '114'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
    JOIN pg_catalog.pg_am am ON am.oid = c.relam
    WHERE i.indexrelid = to_regclass('public.ix_customer_active_without_role_search')
      AND i.indrelid = 'public.customer'::regclass
      AND i.indisvalid AND i.indisready AND i.indnkeyatts = 4
      AND am.amname = 'gin' AND i.indpred IS NOT NULL
);
