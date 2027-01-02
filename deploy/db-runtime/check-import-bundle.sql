BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '10s';
SELECT '이전 7개 적용' AS item, count(*) = 7 AS ok FROM public.flyway_schema_history
  WHERE success AND version IN ('139','140','141','142','143','144','145')
UNION ALL SELECT '실패한 이전 없음', NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success)
UNION ALL SELECT '색인 23개 유효', count(*) = 23 FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
  WHERE c.relnamespace = 'public'::regnamespace AND i.indisvalid AND i.indisready AND c.relname IN (
    'ix_bulk_job_office','ix_bulk_job_active','ix_bulk_job_finished','ix_bulk_job_source_batch','ix_bulk_job_item_result',
    'ix_export_audit_event_job','ix_export_audit_event_office','ix_import_session_office','ix_import_session_running',
    'ix_import_upload_office','ix_import_upload_session','ix_import_upload_active',
    'ix_import_record_link_batch','ix_import_batch_executing','ix_import_batch_session','ix_contract_previous',
    'ix_contract_duplicate_of','ix_contract_followup_task_contract','ix_contract_fee_contract',
    'ix_export_schedule_due','uq_export_job_retry','uq_export_job_schedule','ix_import_upload_document_open')
UNION ALL SELECT '검사 조건 6개 검증', count(*) = 6 FROM pg_constraint
  WHERE convalidated AND conname IN ('export_job_status_check','ck_export_job_period','notification_notification_type_check',
    'export_audit_event_action_check','ck_export_audit_event_job','ck_import_upload_owner')
UNION ALL SELECT '회원 서버가 새 표를 읽고 씀', bool_and(has_table_privilege('sairo_member_runtime', t.tab, 'SELECT')
    AND has_table_privilege('sairo_member_runtime', t.tab, 'INSERT'))
  FROM (VALUES ('public.bulk_job'),('public.bulk_job_item'),('public.export_audit_event'),('public.import_session'),
    ('public.import_upload'),('public.import_upload_part'),('public.export_schedule')) t(tab)
UNION ALL SELECT '운영자 서버가 새 표를 읽고 지우되 만들지 않음', bool_and(has_table_privilege('sairo_operator_runtime', t.tab, 'SELECT')
    AND has_table_privilege('sairo_operator_runtime', t.tab, 'DELETE')
    AND has_table_privilege('sairo_operator_runtime', t.tab, 'INSERT') = (t.tab = 'public.export_audit_event'))
  FROM (VALUES ('public.bulk_job'),('public.bulk_job_item'),('public.export_audit_event'),('public.import_session'),
    ('public.import_upload'),('public.import_upload_part'),('public.export_schedule')) t(tab)
UNION ALL SELECT '새 표에 PUBLIC 권한 없음', NOT EXISTS (
  SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) acl
  WHERE acl.grantee = 0 AND c.relnamespace = 'public'::regnamespace AND c.relname IN (
    'bulk_job','bulk_job_item','export_audit_event','import_session','import_upload','import_upload_part','export_schedule'))
UNION ALL SELECT '꺼 둔 묶음 가져오기와 정기 내보내기 자료 없음',
  NOT EXISTS (SELECT FROM public.import_session) AND NOT EXISTS (SELECT FROM public.export_schedule)
    AND NOT EXISTS (SELECT FROM public.import_upload WHERE kind = 'IMPORT');
ROLLBACK;
