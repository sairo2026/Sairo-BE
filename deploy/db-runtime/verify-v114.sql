SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '114'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
    JOIN pg_catalog.pg_am am ON am.oid = c.relam
    WHERE i.indexrelid = to_regclass('public.ix_customer_active_without_role_search')
      AND i.indrelid = 'public.customer'::regclass
      AND i.indisvalid AND i.indisready AND i.indnkeyatts = 4
      AND am.amname = 'gin'
      AND pg_get_expr(i.indpred, i.indrelid, false) =
          '((NOT has_role_relation) AND (deleted_at IS NULL))'
      AND pg_get_expr(i.indexprs, i.indrelid, false) =
          'lower((name)::text), lower((COALESCE(phone, ''''::character varying))::text), customer_phone_digit_pairs((phone)::text), customer_phone_digit_pairs((secondary_phone)::text)'
      AND ARRAY(
          SELECT op.opcnamespace::regnamespace::text || '.' || op.opcname
          FROM unnest(i.indclass::oid[]) WITH ORDINALITY AS key(oid, position)
          JOIN pg_catalog.pg_opclass op ON op.oid = key.oid
          ORDER BY key.position
      ) = ARRAY['public.gin_trgm_ops', 'public.gin_trgm_ops', 'pg_catalog.array_ops', 'pg_catalog.array_ops']
);
