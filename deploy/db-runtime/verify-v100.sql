SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '100'
    ) AND (
        SELECT count(*) = 4 FROM pg_catalog.pg_index i
        WHERE i.indisvalid AND i.indisready
          AND i.indexrelid IN (
              to_regclass('public.ix_customer_consultation_customer'),
              to_regclass('public.ix_visit_coordination_customer'),
              to_regclass('public.ix_contract_party_customer'),
              to_regclass('public.ix_task_related_customer'))
    );
