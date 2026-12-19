SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '103'
    ) AND EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indisvalid AND i.indisready
          AND i.indexrelid = to_regclass('public.ix_customer_office_visible_cover')
    );
