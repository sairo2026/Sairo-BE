SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '115'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_proc f ON f.oid = t.tgfoid
    WHERE t.tgrelid = 'public.customer_exact_search_row'::regclass
      AND t.tgname = 'customer_exact_phone_pair_sync'
      AND t.tgenabled IN ('O', 'A') AND t.tgtype = 21 AND NOT t.tgisinternal AND f.prosecdef
      AND f.oid = 'public.sairo_customer_exact_phone_pair_sync()'::regprocedure
      AND f.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
) AND (
    SELECT count(*) = 2
    FROM pg_catalog.pg_constraint c
    WHERE c.conrelid = 'public.customer_exact_phone_pair'::regclass
      AND c.contype = 'f' AND c.confdeltype = 'c' AND c.convalidated
      AND (
        (c.conname = 'fk_customer_exact_phone_pair_source'
         AND c.confrelid = 'public.customer'::regclass
         AND c.condeferrable AND c.condeferred
         AND pg_get_constraintdef(c.oid) =
             'FOREIGN KEY (customer_id, office_id) REFERENCES customer(id, office_id) ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED')
        OR (c.conname = 'fk_customer_exact_phone_pair_projection'
            AND c.confrelid = 'public.customer_exact_search_row'::regclass
            AND NOT c.condeferrable
            AND pg_get_constraintdef(c.oid) =
                'FOREIGN KEY (customer_id) REFERENCES customer_exact_search_row(id) ON DELETE CASCADE')
      )
) AND (
    SELECT count(*) = 2
    FROM pg_catalog.pg_index i JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
    JOIN pg_catalog.pg_am am ON am.oid = c.relam
    WHERE i.indrelid = 'public.customer_exact_phone_pair'::regclass
      AND i.indisvalid AND i.indisready AND i.indnatts = 3 AND am.amname = 'btree'
      AND pg_get_indexdef(i.indexrelid, 1, false) = 'office_id'
      AND pg_get_indexdef(i.indexrelid, 2, false) = 'pair'
      AND pg_get_indexdef(i.indexrelid, 3, false) = 'customer_id'
      AND (
        (c.relname = 'ix_customer_exact_phone_pair_active'
         AND pg_get_expr(i.indpred, i.indrelid, false) = '((NOT archived) AND (NOT merged_member))')
        OR (c.relname = 'ix_customer_exact_phone_pair_merged'
            AND pg_get_expr(i.indpred, i.indrelid, false) = 'merged_member')
      )
) AND NOT EXISTS (
    SELECT FROM public.customer c
    JOIN public.customer_exact_search_row r ON r.id = c.id AND r.office_id = c.office_id
    WHERE r.phone_pair_keys IS DISTINCT FROM public.sairo_customer_exact_phone_pairs(c.phone, c.secondary_phone)
) AND NOT EXISTS (
    SELECT FROM public.customer_exact_search_row r
    LEFT JOIN (
        SELECT customer_id, count(*) AS pair_count
        FROM public.customer_exact_phone_pair
        GROUP BY customer_id
    ) p ON p.customer_id = r.id
    WHERE coalesce(p.pair_count, 0) <> cardinality(r.phone_pair_keys)
) AND NOT EXISTS (
    SELECT FROM public.customer_exact_phone_pair p
    JOIN public.customer_exact_search_row r ON r.id = p.customer_id
    WHERE (p.office_id, p.archived, p.merged_member) IS DISTINCT FROM (r.office_id, r.archived, r.merged_member)
       OR p.pair <> ALL(r.phone_pair_keys)
) AND has_table_privilege('sairo_member_runtime', 'public.customer_exact_phone_pair', 'SELECT')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.customer_exact_phone_pair', 'INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.customer_exact_phone_pair', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE')
  AND NOT has_function_privilege('sairo_member_runtime', 'public.sairo_customer_exact_phone_pair_sync()', 'EXECUTE')
  AND NOT has_function_privilege('sairo_operator_runtime', 'public.sairo_customer_exact_phone_pair_sync()', 'EXECUTE')
  AND NOT has_function_privilege('sairo_member_runtime', 'public.sairo_customer_exact_phone_pairs(text,text)', 'EXECUTE')
  AND NOT has_function_privilege('sairo_operator_runtime', 'public.sairo_customer_exact_phone_pairs(text,text)', 'EXECUTE')
  AND NOT has_function_privilege('sairo_member_runtime', 'public.sairo_customer_exact_phone_pair_backfill(bigint,integer)', 'EXECUTE')
  AND NOT has_function_privilege('sairo_operator_runtime', 'public.sairo_customer_exact_phone_pair_backfill(bigint,integer)', 'EXECUTE');
