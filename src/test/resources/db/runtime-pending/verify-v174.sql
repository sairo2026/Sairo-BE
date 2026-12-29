SET search_path = pg_catalog, public;

WITH expected (role_name, table_name, privileges) AS (VALUES
    ('sairo_member_runtime', 'ad_contact', 'INSERT,SELECT,UPDATE'),
    ('sairo_member_runtime', 'ad_channel', 'INSERT,SELECT,UPDATE'),
    ('sairo_member_runtime', 'property_ad_profile', 'INSERT,SELECT,UPDATE'),
    ('sairo_member_runtime', 'ad_posting', 'INSERT,SELECT,UPDATE'),
    ('sairo_member_runtime', 'ad_posting_event', 'INSERT,SELECT'),
    ('sairo_member_runtime', 'ad_inflow', 'DELETE,INSERT,SELECT'),
    ('sairo_member_runtime', 'ad_channel_month', 'INSERT,SELECT,UPDATE'),
    ('sairo_operator_runtime', 'ad_contact', 'DELETE,SELECT'),
    ('sairo_operator_runtime', 'ad_channel', 'DELETE,SELECT'),
    ('sairo_operator_runtime', 'property_ad_profile', 'DELETE,SELECT'),
    ('sairo_operator_runtime', 'ad_posting', 'DELETE,SELECT,UPDATE'),
    ('sairo_operator_runtime', 'ad_posting_event', 'INSERT'),
    ('sairo_operator_runtime', 'ad_inflow', ''),
    ('sairo_operator_runtime', 'ad_channel_month', '')
), actual AS (
    SELECT e.role_name, e.table_name, coalesce((
        SELECT string_agg(p.name, ',' ORDER BY p.name)
        FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES',
                          'TRIGGER', 'MAINTAIN']) AS p (name)
        WHERE has_table_privilege(e.role_name, to_regclass('public.' || e.table_name), p.name)
    ), '') AS privileges
    FROM expected e
)
SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '174'
) AND (SELECT count(*) = 14 FROM expected JOIN actual USING (role_name, table_name, privileges))
  AND NOT EXISTS (
    SELECT FROM (SELECT DISTINCT table_name FROM expected) e
    WHERE has_any_column_privilege('public', to_regclass('public.' || e.table_name),
                                   'SELECT,INSERT,UPDATE'));
