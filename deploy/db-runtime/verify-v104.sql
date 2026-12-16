SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '104'
    ) AND (
        SELECT count(*) FROM pg_catalog.pg_index i
        WHERE i.indisvalid AND i.indisready
          AND i.indexrelid IN (
              to_regclass('public.ix_visit_schedule_item_office_start'),
              to_regclass('public.ix_contract_office_lease_end_open'),
              to_regclass('public.ix_visit_request_office_open'))
    ) = 3;
