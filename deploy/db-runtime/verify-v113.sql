WITH actual AS (
    SELECT office_id, (id & 15)::smallint AS bucket, count(*) AS active_count
    FROM public.property_exact_search_row
    GROUP BY 1, 2
), mismatched AS (
    SELECT a.office_id FROM actual a
    FULL JOIN public.property_active_count c USING (office_id, bucket)
    WHERE a.active_count IS DISTINCT FROM c.active_count
)
SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '113'
) AND NOT EXISTS (SELECT FROM mismatched) AND (
    SELECT count(*) = 2 FROM pg_catalog.pg_trigger
    WHERE tgrelid = 'public.property_exact_search_row'::regclass AND tgenabled = 'O'
      AND tgname IN ('property_active_count_sync', 'property_active_count_clear')
) AND has_table_privilege('sairo_member_runtime', 'public.property_active_count', 'SELECT')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.property_active_count', 'INSERT,UPDATE,DELETE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.property_active_count', 'SELECT,INSERT,UPDATE,DELETE');
