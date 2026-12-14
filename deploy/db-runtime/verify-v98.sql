SELECT has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_original','encrypted_original','SELECT')
   AND has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_original','revoked_at','UPDATE')
   AND has_table_privilege('sairo_operator_runtime','public.billing_withdrawal_original_review','INSERT')
   AND NOT has_table_privilege('sairo_operator_runtime','public.billing_withdrawal_original_review','UPDATE,DELETE')
   AND NOT has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_original','encrypted_original','UPDATE')
   AND NOT has_column_privilege('sairo_member_runtime','public.billing_withdrawal_original','encrypted_original','SELECT')
   AND NOT has_column_privilege('sairo_member_runtime','public.billing_withdrawal_original','purged_at','UPDATE')
   AND NOT has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_original','purged_at','UPDATE')
   AND NOT has_column_privilege('sairo_member_runtime','public.billing_withdrawal_original','refund_id','SELECT')
   AND NOT has_column_privilege('sairo_member_runtime','public.billing_withdrawal_original','revoked_at','UPDATE')
   AND NOT has_table_privilege('sairo_member_runtime','public.billing_withdrawal_original_review','SELECT')
   AND has_table_privilege('sairo_operator_runtime','public.billing_withdrawal_retention_schedule','SELECT')
   AND NOT has_table_privilege('sairo_operator_runtime','public.billing_withdrawal_retention_schedule','INSERT,UPDATE')
   AND NOT has_table_privilege('sairo_member_runtime','public.billing_withdrawal_retention_schedule','SELECT')
   AND NOT has_table_privilege('sairo_member_runtime','public.billing_withdrawal_operational_closed','SELECT')
   AND NOT has_table_privilege('sairo_operator_runtime','public.billing_withdrawal_operational_closed','SELECT')
   AND has_function_privilege('sairo_operator_runtime','public.sairo_purge_withdrawal_originals()','EXECUTE')
   AND NOT has_function_privilege('sairo_member_runtime','public.sairo_purge_withdrawal_originals()','EXECUTE')
   AND EXISTS (SELECT FROM pg_proc WHERE oid = 'public.sairo_purge_withdrawal_originals()'::regprocedure
       AND prosecdef AND proconfig = ARRAY['search_path=pg_catalog, pg_temp'])
   AND NOT EXISTS (SELECT FROM pg_proc,
       LATERAL aclexplode(COALESCE(proacl, acldefault('f', proowner))) acl
       WHERE oid = 'public.sairo_purge_withdrawal_originals()'::regprocedure
         AND acl.grantee = 0 AND acl.privilege_type = 'EXECUTE');
