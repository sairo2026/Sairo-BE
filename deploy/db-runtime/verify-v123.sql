SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '123'
) AND (
    SELECT count(*) = 3 FROM information_schema.columns
    WHERE table_schema = 'public' AND table_name = 'office_membership'
      AND is_nullable = 'YES'
      AND ((column_name = 'legal_identity' AND data_type = 'character varying')
        OR (column_name = 'legal_identity_confirmed_by_membership_id' AND data_type = 'bigint')
        OR (column_name = 'legal_identity_confirmed_at' AND data_type = 'timestamp with time zone'))
) AND (
    SELECT count(*) = 3 FROM pg_catalog.pg_constraint c
    WHERE c.conrelid = 'public.office_membership'::regclass AND c.convalidated
      AND c.conname IN ('ck_office_membership_legal_identity',
                        'ck_office_membership_legal_identity_confirmation',
                        'fk_office_membership_legal_identity_confirmed_by')
) AND (
    SELECT bool_and(has_column_privilege(r.role_name, 'public.office_membership', c.column_name, 'SELECT')
                    AND has_column_privilege(r.role_name, 'public.office_membership', c.column_name, 'UPDATE'))
    FROM (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) AS r(role_name)
    CROSS JOIN (VALUES ('legal_identity'), ('legal_identity_confirmed_by_membership_id'),
                       ('legal_identity_confirmed_at')) AS c(column_name)
) AND NOT has_any_column_privilege('public', 'public.office_membership', 'SELECT,INSERT,UPDATE');
