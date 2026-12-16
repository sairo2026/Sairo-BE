SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '106'
    ) AND (
        SELECT count(*) FROM pg_catalog.pg_index i
        WHERE i.indisvalid AND i.indisready
          AND i.indexrelid IN (
              to_regclass('public.ix_visit_schedule_item_office_start_id'),
              to_regclass('public.ix_visit_coordination_id_scope'))
    ) = 2;
