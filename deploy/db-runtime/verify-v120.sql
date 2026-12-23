SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '120'
) AND to_regclass('public.stored_file_retention') IS NOT NULL
  AND to_regclass('public.stored_file_retention_event') IS NOT NULL
  AND EXISTS (
    SELECT FROM pg_catalog.pg_attribute
    WHERE attrelid = 'public.import_batch'::regclass AND attname = 'file_deleted_at'
      AND NOT attisdropped
) AND (
    SELECT count(*) = 2 FROM public.legal_retention_rule
    WHERE rule_code IN ('OFFICE_REGISTRATION_EVIDENCE', 'IMPORT_SOURCE_FILE')
      AND retention_days = 30 AND status = 'ASSUMPTION'
) AND to_regclass('public.stored_file_retention_scope') IS NOT NULL
  AND (SELECT count(*) = 2 FROM public.stored_file_retention_scope)
  AND has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention', 'SELECT')
  AND has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention', 'INSERT')
  AND has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention', 'UPDATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention', 'DELETE')
  AND has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention_event', 'SELECT')
  AND has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention_event', 'INSERT')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention_event', 'UPDATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention_event', 'DELETE')
  AND has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention_scope', 'SELECT')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention_scope', 'INSERT')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention_scope', 'UPDATE')
  AND NOT has_table_privilege('sairo_operator_runtime', 'public.stored_file_retention_scope', 'DELETE')
  AND NOT has_any_column_privilege('sairo_member_runtime', 'public.stored_file_retention', 'SELECT,INSERT,UPDATE')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.stored_file_retention', 'DELETE')
  AND NOT has_any_column_privilege('sairo_member_runtime', 'public.stored_file_retention_event', 'SELECT,INSERT,UPDATE')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.stored_file_retention_event', 'DELETE')
  AND NOT has_any_column_privilege('sairo_member_runtime', 'public.stored_file_retention_scope', 'SELECT,INSERT,UPDATE')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.stored_file_retention_scope', 'DELETE')
  AND has_sequence_privilege('sairo_operator_runtime', 'public.stored_file_retention_id_seq', 'USAGE')
  AND has_sequence_privilege('sairo_operator_runtime', 'public.stored_file_retention_event_id_seq', 'USAGE')
  AND NOT has_sequence_privilege('sairo_member_runtime', 'public.stored_file_retention_id_seq', 'USAGE')
  AND NOT has_sequence_privilege('sairo_member_runtime', 'public.stored_file_retention_event_id_seq', 'USAGE');
