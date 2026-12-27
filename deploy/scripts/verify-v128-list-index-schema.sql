-- Checked against deploy/db-runtime/verify-v128.sql by the recovery test.
-- Capture the canonical result within the preflight transaction.
SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '128'
) AND to_regclass('public.mobile_device') IS NOT NULL
  AND (
    SELECT count(*) = 11 FROM pg_catalog.pg_attribute
    WHERE attrelid = to_regclass('public.mobile_device') AND attnum > 0 AND NOT attisdropped
      AND attname IN ('id', 'user_id', 'office_id', 'platform', 'token_hash', 'token_cipher',
                      'app_build', 'app_version', 'device_label', 'created_at',
                      'last_registered_at')
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.uq_mobile_device_token_hash')
      AND i.indrelid = to_regclass('public.mobile_device')
      AND i.indisvalid AND i.indisready AND i.indisunique
      AND pg_get_indexdef(i.indexrelid) LIKE '%USING btree (token_hash)%'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.ix_mobile_device_user')
      AND i.indrelid = to_regclass('public.mobile_device')
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND pg_get_indexdef(i.indexrelid) LIKE '%USING btree (user_id)%'
) AND has_table_privilege('sairo_member_runtime', to_regclass('public.mobile_device'), 'SELECT')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.mobile_device'), 'INSERT')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.mobile_device'), 'UPDATE')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.mobile_device'), 'DELETE')
  AND NOT has_table_privilege('sairo_member_runtime', to_regclass('public.mobile_device'), 'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.mobile_device'), 'DELETE')
  AND has_column_privilege('sairo_operator_runtime', to_regclass('public.mobile_device'), 'user_id', 'SELECT')
  AND NOT has_column_privilege('sairo_operator_runtime', to_regclass('public.mobile_device'), 'token_cipher', 'SELECT')
  AND NOT has_column_privilege('sairo_operator_runtime', to_regclass('public.mobile_device'), 'token_hash', 'SELECT')
  AND NOT has_any_column_privilege('sairo_operator_runtime', to_regclass('public.mobile_device'), 'INSERT,UPDATE')
  AND NOT has_table_privilege('sairo_operator_runtime', to_regclass('public.mobile_device'), 'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND NOT has_any_column_privilege('public', to_regclass('public.mobile_device'), 'SELECT,INSERT,UPDATE')
  AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.mobile_device_id_seq'), 'USAGE')
  AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.mobile_device_id_seq'), 'UPDATE')
  AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.mobile_device_id_seq'), 'USAGE,UPDATE') AS v128_list_schema
\gset
