SELECT 'public_database_create_temp=' || has_database_privilege('public', current_database(), 'CREATE,TEMP');
SELECT 'public_schema_create=' || has_schema_privilege('public', 'public', 'CREATE');
SELECT format(
    'role=%s login=%s super=%s createdb=%s createrole=%s replication=%s bypassrls=%s inherit=%s connection_limit=%s member_of=%s database_create_temp=%s',
    r.rolname, r.rolcanlogin, r.rolsuper, r.rolcreatedb, r.rolcreaterole, r.rolreplication, r.rolbypassrls,
    r.rolinherit, r.rolconnlimit,
    COALESCE((SELECT string_agg(g.rolname, ',' ORDER BY g.rolname)
              FROM pg_auth_members m JOIN pg_roles g ON g.oid = m.roleid
              WHERE m.member = r.oid), ''),
    has_database_privilege(r.oid, current_database(), 'CREATE,TEMP'))
FROM pg_roles r
WHERE r.rolcanlogin OR r.rolname IN ('sairo_member_runtime', 'sairo_operator_runtime')
ORDER BY r.rolname;
SELECT 'flyway_max_version=' || COALESCE(max(version::int), 0)
FROM public.flyway_schema_history WHERE success AND version ~ '^[0-9]+$';
SELECT 'grants_marker=' || COALESCE(obj_description('public.flyway_schema_history'::regclass, 'pg_class'), '');
