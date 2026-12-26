SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '127'
) AND to_regclass('public.work_assignment_event') IS NOT NULL
  AND to_regclass('public.work_share') IS NOT NULL
  AND (
    SELECT count(*) = 10 FROM pg_catalog.pg_attribute
    WHERE attrelid = to_regclass('public.work_assignment_event') AND attnum > 0 AND NOT attisdropped
      AND attname IN ('id', 'office_id', 'target_type', 'target_id', 'action',
                      'from_membership_id', 'to_membership_id', 'origin_membership_id',
                      'actor_membership_id', 'created_at')
) AND (
    SELECT count(*) = 6 FROM pg_catalog.pg_attribute
    WHERE attrelid = to_regclass('public.work_share') AND attnum > 0 AND NOT attisdropped
      AND attname IN ('office_id', 'target_type', 'target_id', 'membership_id',
                      'shared_by_membership_id', 'created_at')
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.work_assignment_event_pkey')
      AND i.indrelid = to_regclass('public.work_assignment_event')
      AND i.indisvalid AND i.indisready AND i.indisprimary
      AND pg_get_indexdef(i.indexrelid) LIKE '%USING btree (id)%'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.work_share_pkey')
      AND i.indrelid = to_regclass('public.work_share')
      AND i.indisvalid AND i.indisready AND i.indisprimary
      AND pg_get_indexdef(i.indexrelid) LIKE '%USING btree (target_type, target_id, membership_id)%'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.ix_work_assignment_event_target')
      AND i.indrelid = to_regclass('public.work_assignment_event')
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND pg_get_indexdef(i.indexrelid) LIKE '%USING btree (target_type, target_id, id DESC)%'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.ix_work_share_office_member')
      AND i.indrelid = to_regclass('public.work_share')
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND pg_get_indexdef(i.indexrelid) LIKE '%USING btree (office_id, membership_id, target_type)%'
) AND has_table_privilege('sairo_member_runtime', to_regclass('public.work_assignment_event'), 'SELECT')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.work_assignment_event'), 'INSERT')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.work_assignment_event'), 'DELETE')
  AND NOT has_table_privilege('sairo_member_runtime', to_regclass('public.work_assignment_event'), 'UPDATE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.work_assignment_event'), 'SELECT')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.work_assignment_event'), 'INSERT')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.work_assignment_event'), 'DELETE')
  AND NOT has_table_privilege('sairo_operator_runtime', to_regclass('public.work_assignment_event'), 'UPDATE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.work_share'), 'SELECT')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.work_share'), 'INSERT')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.work_share'), 'DELETE')
  AND NOT has_table_privilege('sairo_member_runtime', to_regclass('public.work_share'), 'UPDATE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.work_share'), 'SELECT')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.work_share'), 'INSERT')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.work_share'), 'DELETE')
  AND NOT has_table_privilege('sairo_operator_runtime', to_regclass('public.work_share'), 'UPDATE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND NOT has_any_column_privilege('public', to_regclass('public.work_assignment_event'), 'SELECT,INSERT,UPDATE')
  AND NOT has_any_column_privilege('public', to_regclass('public.work_share'), 'SELECT,INSERT,UPDATE')
  AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.work_assignment_event_id_seq'), 'USAGE')
  AND has_sequence_privilege('sairo_operator_runtime', to_regclass('public.work_assignment_event_id_seq'), 'USAGE')
  AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.work_assignment_event_id_seq'), 'UPDATE')
  AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.work_assignment_event_id_seq'), 'UPDATE')
  AND NOT has_sequence_privilege('public', to_regclass('public.work_assignment_event_id_seq'), 'USAGE,SELECT,UPDATE');
