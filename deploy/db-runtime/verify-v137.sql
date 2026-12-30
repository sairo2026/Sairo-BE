SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '137'
) AND NOT EXISTS (
    SELECT FROM (VALUES
        ('public.customer_demand_condition', 'ended_at', 'timestamp with time zone'),
        ('public.customer_demand_condition', 'end_reason', 'character varying(20)'),
        ('public.customer_demand_condition', 'ended_by_membership_id', 'bigint'),
        ('public.customer_demand_condition', 'deleted_at', 'timestamp with time zone'),
        ('public.customer_demand_condition', 'deleted_by_membership_id', 'bigint'),
        ('public.property', 'area_source', 'character varying(20)'),
        ('public.property', 'area_source_date', 'date'),
        ('public.property', 'area_source_basis', 'character varying(100)')
    ) expected(relation, name, type)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = to_regclass(expected.relation) AND a.attname = expected.name
          AND NOT a.attisdropped AND NOT a.attnotnull
          AND format_type(a.atttypid, a.atttypmod) = expected.type
          AND has_column_privilege('sairo_member_runtime', a.attrelid, a.attnum, 'SELECT')
          AND has_column_privilege('sairo_member_runtime', a.attrelid, a.attnum, 'UPDATE')
          AND has_column_privilege('sairo_operator_runtime', a.attrelid, a.attnum, 'SELECT')
          AND has_column_privilege('sairo_operator_runtime', a.attrelid, a.attnum, 'UPDATE')
          AND NOT has_column_privilege('public', a.attrelid, a.attnum, 'SELECT,INSERT,UPDATE')
    )
) AND (
    SELECT count(*) = 2 FROM pg_catalog.pg_constraint
    WHERE contype = 'c' AND convalidated
      AND (conrelid, conname) IN (
          ('public.customer_demand_condition'::regclass, 'ck_customer_demand_condition_end'),
          ('public.property'::regclass, 'ck_property_area_source'))
) AND EXISTS (
    SELECT FROM pg_catalog.pg_trigger t
    JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
    WHERE t.tgrelid = 'public.customer_demand_condition'::regclass
      AND t.tgname = 'customer_demand_condition_deleted_role_relation' AND t.tgenabled IN ('O', 'A')
      AND t.tgfoid = to_regprocedure('public.sairo_demand_condition_deleted_changed()')
      AND p.prosecdef
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
      AND NOT has_function_privilege('public', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
) AND EXISTS (
    SELECT FROM pg_catalog.pg_proc p
    WHERE p.oid = to_regprocedure('public.sairo_sync_customer_role_relation(bigint)')
      AND p.prosecdef AND p.prosrc LIKE '%d.deleted_at IS NULL%'
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
      AND NOT has_function_privilege('public', p.oid, 'EXECUTE')
) AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_property_building_name_trgm', 'public.property', $d$USING gin (lower((building_name)::text) gin_trgm_ops) WHERE (building_name IS NOT NULL)$d$),
        ('ix_property_offer_property_status', 'public.property_offer', $d$USING btree (property_id, status)$d$)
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
