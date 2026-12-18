SELECT EXISTS (
    SELECT FROM pg_index i
    JOIN pg_class c ON c.oid = i.indexrelid
    JOIN pg_am m ON m.oid = c.relam
    JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
    JOIN pg_opclass op ON op.oid = i.indclass[0]
    WHERE i.indexrelid = to_regclass('public.ix_customer_exact_visible_name_trgm')
      AND i.indrelid = to_regclass('public.customer_exact_search_row')
      AND i.indisready AND i.indisvalid AND i.indislive AND i.indnkeyatts = 1
      AND m.amname = 'gin' AND a.attname = 'name_folded'
      AND op.opcname = 'gin_trgm_ops' AND op.opcnamespace = 'public'::regnamespace
      AND pg_get_expr(i.indpred, i.indrelid) = '((NOT archived) AND (NOT merged_member))'
) AND EXISTS (
    SELECT FROM pg_index i
    JOIN pg_class c ON c.oid = i.indexrelid
    JOIN pg_am m ON m.oid = c.relam
    WHERE i.indexrelid = to_regclass('public.ix_task_todo_office_due_cover')
      AND i.indrelid = to_regclass('public.task')
      AND i.indisready AND i.indisvalid AND i.indislive AND i.indnkeyatts = 4 AND i.indnatts = 9
      AND m.amname = 'btree' AND i.indoption = '0 0 0 0'::int2vector
      AND ARRAY(
          SELECT pg_get_indexdef(i.indexrelid, n, true)
          FROM generate_series(1, i.indnatts) AS key_position(n)
          ORDER BY n
      ) = ARRAY['office_id', 'due_date', 'due_time', 'id',
                'title', 'assignee_membership_id', 'status', 'source_type', 'source_id']
      AND pg_get_expr(i.indpred, i.indrelid) = '((status)::text = ''TODO''::text)'
) AND EXISTS (
    SELECT FROM public.flyway_schema_history WHERE version = '116' AND success
);
