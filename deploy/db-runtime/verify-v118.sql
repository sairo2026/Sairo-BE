SET search_path = pg_catalog, public;

WITH actual AS (
    SELECT office_id,
           count(*) FILTER (WHERE deleted_at IS NULL) AS active,
           count(*) FILTER (WHERE deleted_at IS NULL AND NOT has_role_relation) AS none
    FROM public.customer
    GROUP BY office_id
), summary AS (
    SELECT office_id, sum(active) AS active, sum(none) AS none
    FROM (
        SELECT office_id, active_count AS active, no_relation_count AS none
        FROM public.customer_summary_count
        UNION ALL
        SELECT office_id, active_delta, no_relation_delta FROM public.customer_summary_delta
    ) merged
    GROUP BY office_id
), mismatched AS (
    SELECT coalesce(a.office_id, s.office_id) AS office_id
    FROM actual a FULL JOIN summary s ON s.office_id = a.office_id
    WHERE coalesce(a.active, 0) <> coalesce(s.active, 0)
       OR coalesce(a.none, 0) <> coalesce(s.none, 0)
)
SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '118'
) AND NOT EXISTS (SELECT FROM mismatched)
  AND (SELECT valid FROM public.customer_summary_state)
  AND (
    SELECT count(*) = 3 FROM pg_catalog.pg_trigger
    WHERE tgrelid = 'public.customer'::regclass AND tgenabled = 'O'
      AND tgname IN ('customer_summary_sync', 'customer_summary_compact', 'customer_summary_clear')
) AND (
    SELECT count(*) = 3 FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = 'public'::regnamespace AND p.prosecdef
      AND p.proconfig IS NOT DISTINCT FROM ARRAY['search_path=pg_catalog, pg_temp']
      AND p.proname IN ('sairo_customer_summary_sync', 'sairo_customer_summary_compact',
                        'sairo_customer_summary_after_statement')
      AND NOT has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
) AND has_table_privilege('sairo_member_runtime', 'public.customer_summary_count', 'SELECT')
  AND has_table_privilege('sairo_member_runtime', 'public.customer_summary_delta', 'SELECT')
  AND has_table_privilege('sairo_member_runtime', 'public.customer_summary_state', 'SELECT')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.customer_summary_count',
                              'INSERT,UPDATE,DELETE')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.customer_summary_delta',
                              'INSERT,UPDATE,DELETE')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.customer_summary_state',
                              'INSERT,UPDATE,DELETE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.customer_summary_count',
                              'SELECT,INSERT,UPDATE,DELETE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.customer_summary_delta',
                              'SELECT,INSERT,UPDATE,DELETE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.customer_summary_state',
                              'SELECT,INSERT,UPDATE,DELETE');
