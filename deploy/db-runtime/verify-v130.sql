-- Fail closed for missing objects, unvalidated identity rules and unexpected grants.
WITH target AS (
    SELECT to_regclass('public.internal_test_office_application') AS tab,
           to_regclass('public.internal_test_office_application_id_seq') AS seq
), roles AS (
    SELECT rolname, oid, rolname = 'sairo_operator_runtime' AS operator_role
    FROM pg_roles WHERE rolname IN ('sairo_member_runtime', 'sairo_operator_runtime')
)
SELECT coalesce(
    tab IS NOT NULL AND seq IS NOT NULL
    AND EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'public.office'::regclass
                AND conname = 'ck_office_internal_test_identity' AND convalidated)
    AND EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = tab AND attname = 'staff_user_id'
                AND NOT attnotnull AND NOT attisdropped)
    AND NOT EXISTS (
        SELECT FROM (VALUES
            ('office', 'sairo_guard_internal_test_office_identity'),
            ('office_membership', 'sairo_guard_internal_test_office_membership'),
            ('billing_internal_test_office_event', 'sairo_guard_isolated_test_office_classification')
        ) expected(rel, guard)
        WHERE NOT EXISTS (
            SELECT FROM pg_trigger t WHERE t.tgrelid = to_regclass('public.' || expected.rel)
                AND t.tgname = expected.guard AND t.tgenabled IN ('O', 'A')
        )
    )
    AND EXISTS (
        SELECT FROM pg_proc p
        WHERE p.oid = to_regprocedure('public.billing_internal_test_office(bigint)')
            AND p.prosecdef AND p.proconfig = ARRAY['search_path=pg_catalog, public, pg_temp']
            AND has_table_privilege(p.proowner, 'public.billing_internal_test_office_event', 'SELECT')
            AND (SELECT bool_and(has_function_privilege(r.oid, p.oid, 'EXECUTE')) FROM roles r)
    )
    AND NOT has_any_column_privilege('public', tab, 'SELECT,INSERT,UPDATE,REFERENCES')
    AND NOT has_table_privilege('public', tab, 'DELETE,TRUNCATE,TRIGGER,MAINTAIN')
    AND NOT has_sequence_privilege('public', seq, 'USAGE,SELECT,UPDATE')
    AND (SELECT count(*) FROM roles) = 2
    AND NOT EXISTS (
        SELECT FROM roles r WHERE
            NOT has_table_privilege(r.oid, tab, 'SELECT')
            OR has_table_privilege(r.oid, tab, 'INSERT') <> r.operator_role
            OR has_any_column_privilege(r.oid, tab, 'INSERT') <> r.operator_role
            OR has_table_privilege(r.oid, tab, 'UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
            OR has_any_column_privilege(r.oid, tab, 'REFERENCES')
            OR has_sequence_privilege(r.oid, seq, 'USAGE') <> r.operator_role
            OR has_sequence_privilege(r.oid, seq, 'SELECT,UPDATE')
            OR EXISTS (
                SELECT FROM pg_attribute c WHERE c.attrelid = tab AND c.attnum > 0 AND NOT c.attisdropped
                AND has_column_privilege(r.oid, tab, c.attnum, 'UPDATE') <>
                    CASE WHEN r.operator_role
                         THEN c.attname IN ('reviewed_at','reviewed_by_operator_id','decision','office_id')
                         ELSE c.attname = 'submitted_at' END
            )
    ), false)
FROM target;
