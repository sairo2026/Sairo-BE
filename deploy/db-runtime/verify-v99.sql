SELECT has_function_privilege('sairo_operator_runtime','public.sairo_purge_application_mail_feedback()','EXECUTE')
   AND NOT has_function_privilege('sairo_member_runtime','public.sairo_purge_application_mail_feedback()','EXECUTE')
   AND NOT EXISTS (SELECT FROM pg_proc,
       LATERAL aclexplode(COALESCE(proacl, acldefault('f', proowner))) acl
       WHERE oid = 'public.sairo_purge_application_mail_feedback()'::regprocedure
         AND acl.grantee = 0 AND acl.privilege_type = 'EXECUTE')
   AND EXISTS (SELECT FROM pg_proc WHERE oid = 'public.sairo_purge_application_mail_feedback()'::regprocedure
       AND prosecdef AND proconfig = ARRAY['search_path=pg_catalog, pg_temp'])
   AND NOT EXISTS (SELECT FROM (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) AS roles(role)
       CROSS JOIN (VALUES ('public.application_mail_feedback'), ('public.application_mail_suppression')) AS tables(name)
       WHERE has_table_privilege(roles.role, tables.name, 'DELETE'))
   AND NOT EXISTS (SELECT FROM (VALUES ('SELECT'), ('INSERT'), ('UPDATE')) AS privileges(name)
       CROSS JOIN (VALUES ('public.application_mail_feedback'), ('public.application_mail_suppression')) AS tables(name)
       WHERE NOT has_table_privilege('sairo_member_runtime', tables.name, privileges.name));
