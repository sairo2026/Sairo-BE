SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '138'
) AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_customer_consultation_revision_consultation', 'public.customer_consultation_revision', $d$USING btree (consultation_id)$d$)
    ) expected(name, relation, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indexrelid = to_regclass('public.' || expected.name)
          AND i.indrelid = to_regclass(expected.relation)
          AND i.indisvalid AND i.indisready
          AND replace(pg_get_indexdef(i.indexrelid), 'public.gin_trgm_ops', 'gin_trgm_ops')
              = 'CREATE INDEX ' || expected.name || ' ON ' || expected.relation || ' ' || expected.definition
    )
);
