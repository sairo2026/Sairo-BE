SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '106'
    ) AND (
        SELECT count(*) FROM pg_catalog.pg_index i
        WHERE i.indisvalid AND i.indisready
          AND i.indexrelid IN (
              to_regclass('public.ix_visit_schedule_item_office_start_id'),
              to_regclass('public.ix_visit_coordination_id_scope'),
              to_regclass('public.ix_visit_coordination_office_cancelled'))
          AND regexp_replace(pg_catalog.pg_get_indexdef(i.indexrelid), ' ON (public\.)?', ' ON ') IN (
              'CREATE INDEX ix_visit_schedule_item_office_start_id ON visit_schedule_item USING btree (office_id, scheduled_start_at, id) INCLUDE (result, coordination_id)',
              'CREATE INDEX ix_visit_coordination_id_scope ON visit_coordination USING btree (id) INCLUDE (office_id, status, manager_membership_id)',
              'CREATE INDEX ix_visit_coordination_office_cancelled ON visit_coordination USING btree (office_id, id) WHERE ((status)::text = ''CANCELLED''::text)')
    ) = 3;
