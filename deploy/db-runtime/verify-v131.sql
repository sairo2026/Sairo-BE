-- Existing application table privileges suffice. Neither trigger runs as its owner.
WITH target AS (
    SELECT to_regclass('public.visit_coordination') AS tab,
           to_regclass('public.visit_customer_link') AS link
)
SELECT coalesce(
    tab IS NOT NULL AND link IS NOT NULL
    AND EXISTS (
        SELECT FROM pg_attribute WHERE attrelid = tab AND attname = 'customer_id'
            AND NOT attnotnull AND NOT attisdropped
    )
    AND EXISTS (
        SELECT FROM pg_constraint WHERE conrelid = tab AND contype = 'c'
            AND conname = 'ck_visit_coordination_deferred_customer' AND convalidated
    )
    AND EXISTS (
        SELECT FROM pg_constraint c
        WHERE c.conrelid = tab AND c.contype = 'f' AND c.convalidated
            AND c.confrelid = to_regclass('public.customer')
            AND c.conkey = ARRAY[
                (SELECT attnum FROM pg_attribute WHERE attrelid = tab AND attname = 'customer_id'),
                (SELECT attnum FROM pg_attribute WHERE attrelid = tab AND attname = 'office_id')]
    )
    AND NOT EXISTS (
        SELECT FROM (VALUES
            ('visit_coordination', 'sairo_guard_visit_customer_attachment'),
            ('visit_customer_link', 'sairo_require_visit_link_customer')
        ) expected(rel, guard)
        WHERE NOT EXISTS (
            SELECT FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
            WHERE t.tgrelid = to_regclass('public.' || expected.rel)
                AND t.tgname = expected.guard AND t.tgenabled IN ('O', 'A')
                AND t.tgfoid = to_regprocedure('public.' || expected.guard || '()')
                AND NOT p.prosecdef AND NOT has_function_privilege('public', p.oid, 'EXECUTE')
        )
    )
    AND has_table_privilege('sairo_member_runtime', tab, 'SELECT')
    AND has_column_privilege('sairo_member_runtime', tab, 'customer_id', 'UPDATE')
    AND has_table_privilege('sairo_member_runtime', link, 'INSERT')
    AND NOT has_table_privilege('public', link, 'INSERT,UPDATE')
    AND NOT has_column_privilege('public', tab, 'customer_id', 'UPDATE'), false)
FROM target;
