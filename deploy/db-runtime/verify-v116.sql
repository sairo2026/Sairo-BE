SELECT EXISTS (
    SELECT FROM pg_index i
    JOIN pg_class c ON c.oid = i.indexrelid
    JOIN pg_am m ON m.oid = c.relam
    JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
    JOIN pg_opclass op ON op.oid = i.indclass[0]
    WHERE i.indexrelid = to_regclass('public.ix_customer_exact_visible_name_trgm')
      AND i.indrelid = to_regclass('public.customer_exact_search_row')
      AND i.indisready AND i.indisvalid AND i.indislive AND i.indnkeyatts = 1
      AND m.amname = 'gin' AND a.attname = 'name_folded'
      AND op.opcname = 'gin_trgm_ops' AND op.opcnamespace = 'public'::regnamespace
      AND pg_get_expr(i.indpred, i.indrelid) = '((NOT archived) AND (NOT merged_member))'
) AND EXISTS (
    SELECT FROM public.flyway_schema_history WHERE version = '116' AND success
);
