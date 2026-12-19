SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '117'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
    JOIN pg_catalog.pg_am am ON am.oid = c.relam
    WHERE i.indexrelid = to_regclass('public.ix_customer_without_role_relation_count')
      AND i.indrelid = 'public.customer'::regclass
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND i.indnatts = 2 AND i.indnkeyatts = 2
      AND am.amname = 'btree'
      AND pg_get_expr(i.indpred, i.indrelid, false) =
          '((NOT has_role_relation) AND (deleted_at IS NULL))'
      AND ARRAY(
          SELECT a.attname::text
          FROM unnest(i.indkey::int2[]) WITH ORDINALITY AS key(attnum, position)
          JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = key.attnum
          ORDER BY key.position
      ) = ARRAY['office_id', 'id']
);
