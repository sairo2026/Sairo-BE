WITH live AS (
    SELECT office_id, manager_membership_id, status, count(*) AS coordination_count
    FROM public.visit_coordination GROUP BY 1, 2, 3
)
SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '107'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index
    WHERE indexrelid = to_regclass('public.ix_customer_office_name_contact_key')
      AND indrelid = 'public.customer'::regclass AND indisvalid AND indisready
) AND (
    SELECT count(*) FROM pg_catalog.pg_trigger t
    JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
    WHERE NOT t.tgisinternal AND t.tgenabled IN ('O', 'A') AND p.prosecdef
      AND (t.tgrelid, t.tgname, p.proname) IN (
          ('public.customer'::regclass, 'customer_role_to_merge_log', 'sairo_customer_role_to_merge_log'),
          ('public.customer_merge_log'::regclass, 'customer_merge_log_role', 'sairo_customer_merge_log_role'),
          ('public.visit_coordination'::regclass, 'visit_coordination_status_count_insert', 'sairo_visit_coordination_status_changed'),
          ('public.visit_coordination'::regclass, 'visit_coordination_status_count_update', 'sairo_visit_coordination_status_changed'),
          ('public.visit_coordination'::regclass, 'visit_coordination_status_count_delete', 'sairo_visit_coordination_status_changed'),
          ('public.visit_coordination'::regclass, 'visit_coordination_status_count_truncate', 'sairo_visit_coordination_truncated')
      )
) = 6 AND NOT EXISTS (
    SELECT FROM public.customer_merge_log l JOIN public.customer c ON c.id = l.merged_customer_id
    WHERE l.merged_role_relation IS DISTINCT FROM c.has_role_relation
       OR l.merged_office_id IS DISTINCT FROM c.office_id
) AND EXISTS (
    SELECT FROM pg_catalog.pg_constraint
    WHERE conrelid = 'public.customer_merge_log'::regclass
      AND conname = 'fk_customer_merge_log_member_office'
      AND contype = 'f' AND convalidated AND confupdtype = 'c'
      AND confrelid = 'public.customer'::regclass
      AND conkey = ARRAY[
          (SELECT attnum FROM pg_catalog.pg_attribute WHERE attrelid = conrelid AND attname = 'merged_customer_id'),
          (SELECT attnum FROM pg_catalog.pg_attribute WHERE attrelid = conrelid AND attname = 'merged_office_id')
      ]
      AND confkey = ARRAY[
          (SELECT attnum FROM pg_catalog.pg_attribute WHERE attrelid = confrelid AND attname = 'id'),
          (SELECT attnum FROM pg_catalog.pg_attribute WHERE attrelid = confrelid AND attname = 'office_id')
      ]
) AND NOT EXISTS (
    SELECT FROM live FULL JOIN public.visit_coordination_status_count stored
      USING (office_id, manager_membership_id, status)
    WHERE live.coordination_count IS DISTINCT FROM stored.coordination_count
) AND has_table_privilege('sairo_member_runtime', 'public.visit_coordination_status_count', 'SELECT')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.visit_coordination_status_count', 'INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.visit_coordination_status_count', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT EXISTS (
      SELECT FROM pg_catalog.pg_proc p
      WHERE p.oid IN (
          'public.sairo_customer_role_to_merge_log()'::regprocedure,
          'public.sairo_customer_merge_log_role()'::regprocedure,
          'public.sairo_visit_coordination_status_changed()'::regprocedure,
          'public.sairo_visit_coordination_truncated()'::regprocedure,
          'public.sairo_apply_coordination_status_delta(bigint,bigint,varchar,bigint)'::regprocedure
      ) AND (has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
          OR has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE'))
  );
