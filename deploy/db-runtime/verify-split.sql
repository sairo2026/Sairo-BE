SELECT count(*) = 2
   AND bool_and(
       r.rolcanlogin AND NOT r.rolsuper AND NOT r.rolcreatedb AND NOT r.rolcreaterole
       AND NOT r.rolreplication AND NOT r.rolbypassrls
       AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member = r.oid)
       AND NOT EXISTS (SELECT FROM pg_class c WHERE c.relowner = r.oid)
       AND NOT has_database_privilege(r.oid, current_database(), 'CREATE,TEMP')
       AND NOT has_schema_privilege(r.oid, 'public', 'CREATE')
       AND has_table_privilege(r.oid, 'public.office', 'SELECT')
       AND has_table_privilege(r.oid, 'public.operator_invitation', 'SELECT')
           = (r.rolname = 'sairo_operator_runtime')
       AND has_table_privilege(r.oid, 'public.password_reset_token', 'SELECT')
           = (r.rolname = 'sairo_member_runtime')
       AND NOT has_table_privilege(r.oid, 'public.flyway_schema_history', 'SELECT')
       AND NOT EXISTS (
           SELECT FROM (VALUES ('public.guest_email_delivery_feedback'),
                               ('public.guest_email_suppression')) AS tables(name)
           WHERE to_regclass(tables.name) IS NOT NULL AND (
               has_table_privilege(r.oid, to_regclass(tables.name), 'SELECT')
                   <> (r.rolname = 'sairo_member_runtime')
               OR has_table_privilege(r.oid, to_regclass(tables.name), 'INSERT')
                   <> (r.rolname = 'sairo_member_runtime')
               OR has_table_privilege(r.oid, to_regclass(tables.name), 'UPDATE')
                   <> (r.rolname = 'sairo_member_runtime')
               OR has_table_privilege(r.oid, to_regclass(tables.name), 'DELETE')
                    <> (r.rolname = 'sairo_member_runtime')
               OR has_table_privilege(r.oid, to_regclass(tables.name), 'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           ))
       AND NOT EXISTS (
           SELECT
           FROM (VALUES ('public.application_mail_feedback', true),
                        ('public.application_mail_suppression', false)) AS tables(name, is_feedback)
           WHERE to_regclass(tables.name) IS NOT NULL AND (
               NOT has_table_privilege(r.oid, to_regclass(tables.name), 'SELECT')
               OR has_table_privilege(r.oid, to_regclass(tables.name), 'INSERT')
                   <> (r.rolname = 'sairo_member_runtime' OR tables.is_feedback)
               OR has_table_privilege(r.oid, to_regclass(tables.name), 'UPDATE')
                   <> (r.rolname = 'sairo_member_runtime' OR tables.is_feedback)
               OR has_table_privilege(r.oid, to_regclass(tables.name), 'DELETE')
                    <> (r.rolname = 'sairo_member_runtime'
                        AND to_regprocedure('public.sairo_purge_application_mail_feedback()') IS NULL)
               OR has_table_privilege(r.oid, to_regclass(tables.name), 'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           ))
       AND NOT EXISTS (
           SELECT FROM (SELECT to_regclass('public.enterprise_quote_acceptance_evidence') AS id) t
           WHERE t.id IS NOT NULL AND (
               has_table_privilege(r.oid, t.id, 'SELECT')
                   <> (r.rolname = 'sairo_member_runtime')
               OR has_table_privilege(r.oid, t.id, 'INSERT')
                   <> (r.rolname = 'sairo_member_runtime')
               OR has_table_privilege(r.oid, t.id, 'UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           )))
   AND NOT has_database_privilege('public', current_database(), 'CREATE,TEMP')
   AND NOT has_schema_privilege('public', 'public', 'CREATE')
FROM pg_roles r
WHERE r.rolname IN ('sairo_member_runtime', 'sairo_operator_runtime');
