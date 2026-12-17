WITH live AS (
    SELECT office_id, archived, shard, ARRAY[
        count(*) FILTER (WHERE strpos(numbers, '0') > 0),
        count(*) FILTER (WHERE strpos(numbers, '1') > 0),
        count(*) FILTER (WHERE strpos(numbers, '2') > 0),
        count(*) FILTER (WHERE strpos(numbers, '3') > 0),
        count(*) FILTER (WHERE strpos(numbers, '4') > 0),
        count(*) FILTER (WHERE strpos(numbers, '5') > 0),
        count(*) FILTER (WHERE strpos(numbers, '6') > 0),
        count(*) FILTER (WHERE strpos(numbers, '7') > 0),
        count(*) FILTER (WHERE strpos(numbers, '8') > 0),
        count(*) FILTER (WHERE strpos(numbers, '9') > 0)
    ] AS digit_counts
    FROM (
        SELECT c.office_id, c.deleted_at IS NOT NULL AS archived,
               (c.id & 63)::smallint AS shard,
               coalesce(c.phone, '') || coalesce(c.secondary_phone, '') AS numbers
        FROM public.customer c
    ) customers GROUP BY office_id, archived, shard
)
SELECT NOT EXISTS (SELECT FROM public.customer_phone_digit_pending) AND EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '108'
) AND NOT EXISTS (
    SELECT FROM live FULL JOIN public.customer_phone_digit_count stored USING (office_id, archived, shard)
    WHERE coalesce(live.digit_counts, array_fill(0::bigint, ARRAY[10]))
          IS DISTINCT FROM coalesce(stored.digit_counts, array_fill(0::bigint, ARRAY[10]))
) AND (
    SELECT count(*) FROM pg_catalog.pg_trigger t
    WHERE t.tgrelid = 'public.customer'::regclass AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
      AND t.tgfoid = 'public.sairo_customer_sync_phone_digit_counts()'::regprocedure
      AND t.tgname IN ('customer_phone_digit_count_insert', 'customer_phone_digit_count_update',
                       'customer_phone_digit_count_delete', 'customer_phone_digit_count_truncate')
) = 4
  AND EXISTS (
      SELECT FROM pg_catalog.pg_trigger t
      WHERE t.tgrelid = 'public.customer_phone_digit_pending'::regclass
        AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A') AND t.tgdeferrable AND t.tginitdeferred
        AND t.tgfoid = 'public.sairo_customer_flush_phone_digit_counts()'::regprocedure
        AND t.tgname = 'customer_phone_digit_count_flush'
  )
  AND has_table_privilege('sairo_member_runtime', 'public.customer_phone_digit_count', 'SELECT')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.customer_phone_digit_count', 'INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.customer_phone_digit_count', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')
  AND has_table_privilege('sairo_member_runtime', 'public.customer_phone_digit_transaction_delta', 'SELECT')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.customer_phone_digit_transaction_delta', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.customer_phone_digit_pending', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.customer_phone_digit_pending', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT EXISTS (
      SELECT FROM pg_catalog.pg_proc p
      WHERE p.oid IN (
          'public.sairo_customer_sync_phone_digit_counts()'::regprocedure,
          'public.sairo_customer_flush_phone_digit_counts()'::regprocedure,
          'public.sairo_customer_add_phone_digit_counts(bigint,boolean,smallint,bigint[])'::regprocedure
      ) AND (has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
          OR has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE'))
  );
