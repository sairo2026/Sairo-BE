-- split-migration: V173__reopen_ended_flat_rate_subscription.sql
-- split-steps: apply
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '173'
) AND to_regclass('public.billing_flat_rate_contract_closure') IS NOT NULL
  AND to_regprocedure('public.billing_flat_rate_contract_ended(uuid)') IS NOT NULL
  AND to_regprocedure('public.billing_resubscription_contract_valid(public.billing_flat_rate_contract)') IS NOT NULL
  AND EXISTS (
    SELECT FROM pg_catalog.pg_trigger t
    WHERE t.tgrelid = to_regclass('public.billing_flat_rate_contract_closure')
      AND t.tgname = 'billing_guard_flat_rate_contract_closure'
      AND t.tgenabled = 'O' AND NOT t.tgisinternal
) AND EXISTS (
    SELECT FROM pg_catalog.pg_constraint c
    WHERE c.conrelid = to_regclass('public.billing_flat_rate_contract')
      AND c.conname = 'uq_billing_flat_rate_contract_round' AND c.contype = 'u'
) AND has_table_privilege('sairo_member_runtime', to_regclass('public.billing_flat_rate_contract_closure'), 'SELECT')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.billing_flat_rate_contract_closure'), 'INSERT')
  AND NOT has_table_privilege('sairo_member_runtime', to_regclass('public.billing_flat_rate_contract_closure'), 'UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND NOT has_any_column_privilege('sairo_member_runtime', to_regclass('public.billing_flat_rate_contract_closure'), 'UPDATE')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.billing_flat_rate_contract_closure'), 'SELECT')
  AND NOT has_table_privilege('sairo_operator_runtime', to_regclass('public.billing_flat_rate_contract_closure'), 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND NOT has_any_column_privilege('sairo_operator_runtime', to_regclass('public.billing_flat_rate_contract_closure'), 'INSERT,UPDATE')
  AND NOT has_any_column_privilege('public', to_regclass('public.billing_flat_rate_contract_closure'), 'SELECT,INSERT,UPDATE');
