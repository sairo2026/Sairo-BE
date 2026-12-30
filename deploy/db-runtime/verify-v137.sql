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
          AND has_column_privilege('sairo_member_runtime', a.attrelid, a.attnum, 'INSERT')
          AND has_column_privilege('sairo_member_runtime', a.attrelid, a.attnum, 'UPDATE')
          AND has_column_privilege('sairo_operator_runtime', a.attrelid, a.attnum, 'SELECT')
          AND has_column_privilege('sairo_operator_runtime', a.attrelid, a.attnum, 'INSERT')
          AND has_column_privilege('sairo_operator_runtime', a.attrelid, a.attnum, 'UPDATE')
          AND NOT has_column_privilege('public', a.attrelid, a.attnum, 'SELECT,INSERT,UPDATE')
    )
) AND NOT EXISTS (
    SELECT FROM (VALUES
        ('public.customer_demand_condition', 'ck_customer_demand_condition_end', ARRAY[
            $d$CHECK ((((ended_at IS NULL) = (end_reason IS NULL)) AND ((end_reason IS NULL) OR ((end_reason)::text = ANY ((ARRAY['CONTRACTED'::character varying, 'FAILED'::character varying, 'OTHER'::character varying])::text[])))))$d$,
            $d$CHECK ((((ended_at IS NULL) = (end_reason IS NULL)) AND ((end_reason IS NULL) OR ((end_reason)::text = ANY (ARRAY[('CONTRACTED'::character varying)::text, ('FAILED'::character varying)::text, ('OTHER'::character varying)::text])))))$d$]),
        ('public.property', 'ck_property_area_source', ARRAY[
            $d$CHECK ((((area_source IS NULL) OR ((area_source)::text = ANY ((ARRAY['OFFICIAL'::character varying, 'MANUAL'::character varying])::text[]))) AND ((area_source_date IS NULL) OR (NOT ((area_source)::text IS DISTINCT FROM 'OFFICIAL'::text)))))$d$,
            $d$CHECK ((((area_source IS NULL) OR ((area_source)::text = ANY (ARRAY[('OFFICIAL'::character varying)::text, ('MANUAL'::character varying)::text]))) AND ((area_source_date IS NULL) OR (NOT ((area_source)::text IS DISTINCT FROM 'OFFICIAL'::text)))))$d$])
    ) expected(relation, name, definitions)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_constraint c
        WHERE c.conrelid = to_regclass(expected.relation) AND c.conname = expected.name
          AND c.contype = 'c' AND c.convalidated
          AND pg_get_constraintdef(c.oid) = ANY (expected.definitions)
    )
) AND EXISTS (
    SELECT FROM pg_catalog.pg_trigger t
    JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
    WHERE t.tgrelid = 'public.customer_demand_condition'::regclass
      AND t.tgname = 'customer_demand_condition_deleted_role_relation' AND t.tgenabled IN ('O', 'A')
      AND replace(pg_get_triggerdef(t.oid), 'EXECUTE FUNCTION public.', 'EXECUTE FUNCTION ')
          = 'CREATE TRIGGER customer_demand_condition_deleted_role_relation AFTER UPDATE OF deleted_at'
            || ' ON public.customer_demand_condition FOR EACH ROW'
            || ' WHEN ((old.deleted_at IS DISTINCT FROM new.deleted_at))'
            || ' EXECUTE FUNCTION sairo_demand_condition_deleted_changed()'
      AND t.tgfoid = to_regprocedure('public.sairo_demand_condition_deleted_changed()')
      AND p.prosecdef
      AND btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))
          = 'BEGIN PERFORM public.sairo_sync_customer_role_relation(NEW.customer_id); RETURN NULL; END;'
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
      AND NOT has_function_privilege('public', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
) AND EXISTS (
    SELECT FROM pg_catalog.pg_proc p
    WHERE p.oid = to_regprocedure('public.sairo_sync_customer_role_relation(bigint)')
      AND p.prosecdef
      AND btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))
          = 'BEGIN PERFORM 1 FROM public.customer WHERE id = p_customer FOR NO KEY UPDATE;'
            || ' UPDATE public.customer c SET has_role_relation = r.related FROM ('
            || ' SELECT EXISTS ( SELECT FROM public.customer_demand_condition d'
            || ' WHERE d.customer_id = p_customer AND d.deleted_at IS NULL)'
            || ' OR EXISTS ( SELECT FROM public.property_owner_occupant o WHERE o.customer_id = p_customer)'
            || ' AS related ) r'
            || ' WHERE c.id = p_customer AND c.has_role_relation IS DISTINCT FROM r.related; END;'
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
