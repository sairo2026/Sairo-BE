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
   AND NOT has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_original_hold','released_at','UPDATE')
   AND NOT has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_original_hold','released_by','INSERT')
   AND NOT has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_original_hold','hold_until','INSERT')
   AND NOT has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_original_hold','hold_until','UPDATE')
   AND NOT has_table_privilege('sairo_operator_runtime','public.billing_withdrawal_original_hold','DELETE')
   AND has_column_privilege('sairo_member_runtime','public.billing_withdrawal_parent_retention_pending','refund_id','SELECT')
   AND has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_parent_retention_pending','refund_id','SELECT')
   AND NOT has_column_privilege('sairo_operator_runtime','public.billing_withdrawal_parent_retention_pending','id','SELECT')
   AND EXISTS (SELECT FROM pg_trigger WHERE tgrelid = 'public.billing_withdrawal_original'::regclass
       AND tgname = 'protect_withdrawal_original_delete' AND tgenabled = 'O')
   AND has_function_privilege('sairo_operator_runtime','public.sairo_release_withdrawal_original_hold(bigint, uuid, bigint)','EXECUTE')
   AND NOT has_function_privilege('sairo_member_runtime','public.sairo_release_withdrawal_original_hold(bigint, uuid, bigint)','EXECUTE')
   AND EXISTS (SELECT FROM pg_proc WHERE oid = 'public.sairo_release_withdrawal_original_hold(bigint, uuid, bigint)'::regprocedure
       AND prosecdef AND proconfig = ARRAY['search_path=pg_catalog, pg_temp'])
   AND has_function_privilege('sairo_operator_runtime','public.sairo_place_withdrawal_original_hold(bigint, uuid, bigint, text, timestamptz)','EXECUTE')
   AND NOT has_function_privilege('sairo_member_runtime','public.sairo_place_withdrawal_original_hold(bigint, uuid, bigint, text, timestamptz)','EXECUTE')
   AND EXISTS (SELECT FROM pg_proc WHERE oid = 'public.sairo_place_withdrawal_original_hold(bigint, uuid, bigint, text, timestamptz)'::regprocedure
       AND prosecdef AND proconfig = ARRAY['search_path=pg_catalog, pg_temp'])
   AND has_function_privilege('sairo_operator_runtime','public.sairo_purge_withdrawal_originals()','EXECUTE')
   AND NOT has_function_privilege('sairo_member_runtime','public.sairo_purge_withdrawal_originals()','EXECUTE')
   AND EXISTS (SELECT FROM pg_proc WHERE oid = 'public.sairo_purge_withdrawal_originals()'::regprocedure
       AND prosecdef AND proconfig = ARRAY['search_path=pg_catalog, pg_temp'])
   AND NOT EXISTS (SELECT FROM pg_proc,
       LATERAL aclexplode(COALESCE(proacl, acldefault('f', proowner))) acl
       WHERE oid = 'public.sairo_purge_withdrawal_originals()'::regprocedure
         AND acl.grantee = 0 AND acl.privilege_type = 'EXECUTE');
