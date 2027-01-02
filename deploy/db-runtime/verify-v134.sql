SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '134'
) AND NOT EXISTS (
    SELECT FROM (VALUES
        ('public.customer_demand_condition', 'office_id', 'bigint')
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
) AND EXISTS (
    SELECT FROM pg_catalog.pg_trigger t
    JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
    WHERE t.tgrelid = 'public.customer_demand_condition'::regclass
      AND t.tgname = 'customer_demand_condition_office' AND t.tgenabled IN ('O', 'A')
      AND replace(pg_get_triggerdef(t.oid), 'EXECUTE FUNCTION public.', 'EXECUTE FUNCTION ')
          = 'CREATE TRIGGER customer_demand_condition_office BEFORE INSERT OR UPDATE OF customer_id'
            || ' ON public.customer_demand_condition FOR EACH ROW'
            || ' EXECUTE FUNCTION sairo_set_demand_condition_office()'
      AND t.tgfoid = to_regprocedure('public.sairo_set_demand_condition_office()')
      AND NOT p.prosecdef
      AND btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))
          = 'BEGIN SELECT c.office_id INTO NEW.office_id FROM public.customer c'
            || ' WHERE c.id = NEW.customer_id; RETURN NEW; END;'
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
      AND NOT has_function_privilege('public', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
) AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_customer_demand_condition_office_recent', 'public.customer_demand_condition', $d$USING btree (office_id, id DESC)$d$),
        ('ix_customer_demand_region_condition', 'public.customer_demand_region', $d$USING btree (demand_condition_id)$d$),
        ('ix_property_office_listed_updated', 'public.property', $d$USING btree (office_id, updated_at DESC, id DESC) WHERE ((deleted_at IS NULL) AND ((registration_stage)::text = 'ACTIVE'::text))$d$)
    ) expected(name, relation, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indexrelid = to_regclass('public.' || expected.name)
          AND i.indrelid = to_regclass(expected.relation)
          AND i.indisvalid AND i.indisready
          AND replace(pg_get_indexdef(i.indexrelid), 'public.gin_trgm_ops', 'gin_trgm_ops')
              = 'CREATE INDEX ' || expected.name || ' ON ' || expected.relation || ' ' || expected.definition
    )
) AND NOT EXISTS (
    SELECT FROM public.customer_demand_condition d
    JOIN public.customer c ON c.id = d.customer_id
    WHERE to_jsonb(d) ->> 'office_id' IS DISTINCT FROM c.office_id::text
);
