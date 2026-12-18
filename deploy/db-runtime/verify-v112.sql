SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '112'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index
    WHERE indexrelid = to_regclass('public.ix_customer_exact_merged_scope')
      AND indisvalid AND indisready AND indpred IS NOT NULL
) AND (
    SELECT count(*) = 2 FROM pg_catalog.pg_trigger
    WHERE tgrelid = 'public.customer_merge_log'::regclass AND tgenabled = 'O'
      AND tgname IN ('customer_exact_merge_member_sync', 'customer_exact_merge_member_clear')
) AND NOT EXISTS (
    SELECT 1 FROM public.customer_merge_log l
    LEFT JOIN public.customer_exact_search_row c ON c.id = l.merged_customer_id
    WHERE c.merged_member IS DISTINCT FROM true OR c.office_id IS DISTINCT FROM l.merged_office_id
) AND NOT EXISTS (
    SELECT 1 FROM public.customer_exact_search_row c
    WHERE c.merged_member AND NOT EXISTS (
        SELECT 1 FROM public.customer_merge_log l
        WHERE l.merged_customer_id = c.id AND l.merged_office_id = c.office_id)
);
