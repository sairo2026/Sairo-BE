SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '121'
) AND (
    SELECT count(*)
    FROM (VALUES
        ('ix_office_search_name_trgm', 'gin', 'lower((name)::text)', NULL::text),
        ('ix_office_search_address_trgm', 'gin', 'lower((address)::text)', NULL),
        ('ix_office_search_authority_trgm', 'gin', 'lower((registration_authority)::text)', NULL),
        ('ix_office_search_business_number', 'btree', NULL, 'business_registration_number'),
        ('ix_office_search_license_number', 'btree', NULL, 'real_estate_license_number')
    ) AS expected(name, method, expression, key_column)
    JOIN pg_catalog.pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
    JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
    JOIN pg_catalog.pg_am am ON am.oid = c.relam
    WHERE i.indrelid = 'public.office'::regclass
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND i.indnatts = 1 AND i.indnkeyatts = 1
      AND am.amname = expected.method
      AND pg_get_expr(i.indpred, i.indrelid, false) = '(closed_at IS NULL)'
      AND (
          (expected.expression IS NULL AND i.indexprs IS NULL
           AND (SELECT a.attname FROM pg_catalog.pg_attribute a
                WHERE a.attrelid = i.indrelid AND a.attnum = i.indkey[0]) = expected.key_column)
          OR (expected.expression IS NOT NULL
              AND pg_get_expr(i.indexprs, i.indrelid, false) = expected.expression
              AND (SELECT op.opcnamespace::regnamespace::text || '.' || op.opcname
                   FROM pg_catalog.pg_opclass op WHERE op.oid = i.indclass[0]) = 'public.gin_trgm_ops')
      )
) = 5;
