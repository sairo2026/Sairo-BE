SET search_path = pg_catalog, public;

SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '101'
    ) AND EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indisvalid AND i.indisready
          AND i.indexrelid = to_regclass('public.ix_customer_without_role_relation')
          AND i.indrelid = 'public.customer'::regclass
          AND i.indnkeyatts = 3 AND i.indnatts = 6
          AND pg_catalog.pg_get_indexdef(i.indexrelid) LIKE
              '% USING btree (office_id, updated_at DESC, id DESC) INCLUDE (name, phone, secondary_phone) WHERE %'
          AND pg_catalog.pg_get_expr(i.indpred, i.indrelid, false) =
              '((NOT has_role_relation) AND (deleted_at IS NULL))'
    ) AND (
        SELECT count(*) = 2 FROM pg_catalog.pg_trigger t
        WHERE NOT t.tgisinternal AND t.tgenabled = 'O'
          AND t.tgname IN ('customer_demand_condition_role_relation',
                           'property_owner_occupant_role_relation')
    ) AND (
        SELECT pg_catalog.pg_get_expr(d.adbin, d.adrelid) = 'false'
        FROM pg_catalog.pg_attrdef d
        JOIN pg_catalog.pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum
        WHERE d.adrelid = 'public.customer'::regclass AND a.attname = 'has_role_relation'
    ) AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_proc p
        WHERE p.proname IN ('sairo_sync_customer_role_relation',
                            'sairo_customer_role_relation_changed')
          AND p.pronamespace = 'public'::regnamespace
          AND (NOT p.prosecdef
               OR p.proconfig IS DISTINCT FROM ARRAY['search_path=pg_catalog, pg_temp']
               OR has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
               OR has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE'))
    ) AND NOT EXISTS (
        SELECT FROM public.customer c
        WHERE c.has_role_relation IS DISTINCT FROM (
            EXISTS (SELECT FROM public.customer_demand_condition d WHERE d.customer_id = c.id
                    AND to_jsonb(d) ->> 'deleted_at' IS NULL)
            OR EXISTS (SELECT FROM public.property_owner_occupant o WHERE o.customer_id = c.id))
    );
