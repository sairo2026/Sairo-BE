SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '120'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
    JOIN pg_catalog.pg_am am ON am.oid = c.relam
    WHERE i.indexrelid = to_regclass('public.ix_customer_exact_search_bits_cover')
      AND i.indrelid = 'public.customer_exact_search_row'::regclass
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND i.indnatts = 5 AND i.indnkeyatts = 3
      AND am.amname = 'btree'
      AND pg_get_expr(i.indpred, i.indrelid, false) = '(NOT merged_member)'
      AND ARRAY(
          SELECT a.attname::text
          FROM unnest(i.indkey::int2[]) WITH ORDINALITY AS key(attnum, position)
          JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = key.attnum
          ORDER BY key.position
      ) = ARRAY['office_id', 'archived', 'id', 'name_folded', 'phone_digit_bits']
);
