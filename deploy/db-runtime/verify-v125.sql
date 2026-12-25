SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '125'
) AND to_regclass('public.billing_live_office_opening_event') IS NOT NULL
  AND to_regprocedure('public.billing_live_office_open(bigint)') IS NOT NULL
  AND to_regprocedure('public.billing_guard_live_office_opening_event()') IS NOT NULL
  AND (
    SELECT count(*) = 6 FROM pg_catalog.pg_attribute
    WHERE attrelid = to_regclass('public.billing_live_office_opening_event') AND attnum > 0 AND NOT attisdropped
      AND attname IN ('id', 'office_id', 'action', 'operator_id', 'reason', 'recorded_at')
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.ix_billing_live_office_opening_office')
      AND i.indrelid = to_regclass('public.billing_live_office_opening_event')
      AND i.indisvalid AND i.indisready
      AND pg_get_indexdef(i.indexrelid) LIKE '%USING btree (office_id, id DESC)%'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_trigger t
    WHERE t.tgrelid = to_regclass('public.billing_live_office_opening_event')
      AND t.tgname = 'billing_guard_live_office_opening_event'
      AND t.tgenabled = 'O' AND NOT t.tgisinternal
      AND t.tgfoid = to_regprocedure('public.billing_guard_live_office_opening_event()')
      AND (t.tgtype & 1) = 1 AND (t.tgtype & 2) = 2 AND (t.tgtype & 4) = 4
      AND (t.tgtype & 8) = 8 AND (t.tgtype & 16) = 16
) AND has_column_privilege('sairo_member_runtime', to_regclass('public.billing_live_office_opening_event'), 'id', 'SELECT')
  AND has_column_privilege('sairo_member_runtime', to_regclass('public.billing_live_office_opening_event'), 'office_id', 'SELECT')
  AND has_column_privilege('sairo_member_runtime', to_regclass('public.billing_live_office_opening_event'), 'action', 'SELECT')
  AND NOT has_column_privilege('sairo_member_runtime', to_regclass('public.billing_live_office_opening_event'), 'operator_id', 'SELECT')
  AND NOT has_column_privilege('sairo_member_runtime', to_regclass('public.billing_live_office_opening_event'), 'reason', 'SELECT')
  AND NOT has_column_privilege('sairo_member_runtime', to_regclass('public.billing_live_office_opening_event'), 'recorded_at', 'SELECT')
  AND NOT has_any_column_privilege('sairo_member_runtime', to_regclass('public.billing_live_office_opening_event'), 'INSERT,UPDATE')
  AND NOT has_table_privilege('sairo_member_runtime', to_regclass('public.billing_live_office_opening_event'), 'DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.billing_live_office_opening_event'), 'SELECT')
  AND has_table_privilege('sairo_operator_runtime', to_regclass('public.billing_live_office_opening_event'), 'INSERT')
  AND NOT has_table_privilege('sairo_operator_runtime', to_regclass('public.billing_live_office_opening_event'), 'UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND NOT has_any_column_privilege('sairo_operator_runtime', to_regclass('public.billing_live_office_opening_event'), 'UPDATE')
  AND NOT has_any_column_privilege('public', to_regclass('public.billing_live_office_opening_event'), 'SELECT,INSERT,UPDATE')
  AND has_sequence_privilege('sairo_operator_runtime', to_regclass('public.billing_live_office_opening_event_id_seq'), 'USAGE')
  AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.billing_live_office_opening_event_id_seq'), 'UPDATE')
  AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.billing_live_office_opening_event_id_seq'), 'USAGE,UPDATE');
