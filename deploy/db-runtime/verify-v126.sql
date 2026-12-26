SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '126'
) AND EXISTS (
    SELECT
    FROM pg_catalog.pg_index i
    JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
    JOIN pg_catalog.pg_am am ON am.oid = c.relam
    WHERE i.indexrelid = to_regclass('public.ix_property_address_detail_key_trgm')
      AND i.indrelid = 'public.property'::regclass
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND i.indnatts = 1 AND i.indnkeyatts = 1
      AND i.indpred IS NULL
      AND am.amname = 'gin'
      AND position('address_detail' IN pg_get_expr(i.indexprs, i.indrelid, false)) > 0
      AND position('regexp_replace' IN pg_get_expr(i.indexprs, i.indrelid, false)) > 0
      AND (SELECT op.opcnamespace::regnamespace::text || '.' || op.opcname
           FROM pg_catalog.pg_opclass op WHERE op.oid = i.indclass[0]) = 'public.gin_trgm_ops'
);
