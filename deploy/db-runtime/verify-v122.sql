SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '122'
) AND to_regclass('public.legal_notice_confirmation') IS NOT NULL
  AND (
    SELECT count(*) = 10 FROM pg_catalog.pg_attribute
    WHERE attrelid = to_regclass('public.legal_notice_confirmation') AND attnum > 0 AND NOT attisdropped
      AND attname IN ('id', 'route_code', 'item_code', 'notice_version', 'content_sha256',
                      'user_id', 'office_id', 'registration_id', 'confirmation_kind',
                      'confirmed_at')
) AND (
    SELECT count(*) = 4 FROM pg_catalog.pg_index i
    WHERE i.indrelid = to_regclass('public.legal_notice_confirmation') AND i.indisvalid AND i.indisready
      AND i.indexrelid IN (to_regclass('public.uq_legal_notice_confirmation_once'),
                           to_regclass('public.uq_legal_notice_confirmation_registration'),
                           to_regclass('public.ix_legal_notice_confirmation_office_route'),
                           to_regclass('public.ix_legal_notice_confirmation_user_route'))
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.uq_legal_notice_confirmation_once') AND i.indisunique
      AND pg_get_expr(i.indpred, i.indrelid, false) LIKE '%SIGNUP%'
      AND pg_get_expr(i.indpred, i.indrelid, false) NOT LIKE '%OFFICE_REGISTER%'
      AND pg_get_expr(i.indpred, i.indrelid, false) NOT LIKE '%STAFF_REQUEST%'
      AND pg_get_expr(i.indpred, i.indrelid, false) NOT LIKE '%INVITE_ACCEPT%'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index i
    WHERE i.indexrelid = to_regclass('public.uq_legal_notice_confirmation_registration') AND i.indisunique
      AND pg_get_indexdef(i.indexrelid) LIKE '%USING btree (registration_id, notice_version)%'
      AND pg_get_expr(i.indpred, i.indrelid, false) LIKE '%registration_id IS NOT NULL%'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_trigger t
    WHERE t.tgrelid = to_regclass('public.legal_notice_confirmation')
      AND t.tgname = 'trg_legal_notice_confirmation_guard'
      AND t.tgenabled = 'O' AND NOT t.tgisinternal
      AND t.tgfoid = to_regprocedure('public.legal_notice_confirmation_guard()')
      AND (t.tgtype & 1) = 1 AND (t.tgtype & 2) = 2 AND (t.tgtype & 8) = 8 AND (t.tgtype & 16) = 16
      AND (t.tgtype & 4) = 0
) AND has_table_privilege('sairo_member_runtime', to_regclass('public.legal_notice_confirmation'), 'SELECT')
  AND has_table_privilege('sairo_member_runtime', to_regclass('public.legal_notice_confirmation'), 'INSERT')
  AND NOT has_table_privilege('sairo_member_runtime', to_regclass('public.legal_notice_confirmation'), 'UPDATE')
  AND NOT has_table_privilege('sairo_member_runtime', to_regclass('public.legal_notice_confirmation'), 'DELETE')
  AND NOT has_table_privilege('sairo_member_runtime', to_regclass('public.legal_notice_confirmation'), 'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
  AND NOT has_any_column_privilege('sairo_member_runtime', to_regclass('public.legal_notice_confirmation'), 'UPDATE')
  AND NOT has_any_column_privilege('sairo_operator_runtime', to_regclass('public.legal_notice_confirmation'), 'SELECT,INSERT,UPDATE')
  AND NOT has_table_privilege('sairo_operator_runtime', to_regclass('public.legal_notice_confirmation'), 'DELETE,TRUNCATE')
  AND NOT has_any_column_privilege('public', to_regclass('public.legal_notice_confirmation'), 'SELECT,INSERT,UPDATE')
  AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.legal_notice_confirmation_id_seq'), 'USAGE')
  AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.legal_notice_confirmation_id_seq'), 'UPDATE')
  AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.legal_notice_confirmation_id_seq'), 'USAGE,UPDATE');
