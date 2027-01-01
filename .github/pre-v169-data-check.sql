-- 읽기 전용. V132에서 V169로 올리기 전에 한 번 돌린다. V132에서만 쓴다. 건수와 표 크기만 나온다.
-- 표 주인인 마이그레이션 계정으로 돌린다. 다른 계정이면 표를 읽지 못할 수 있다.
-- A, B, C가 모두 0이어야 한다. A5만 예외로, 이미 만든 색인이 있으면 정의를 따로 견준다.
-- C는 V132에서도 지켜지던 값이다. 어긋나 있으면 마이그레이션이 끝난 뒤 split-apply.sh가 멈추고 스스로 고치지 않는다.
-- D는 잠금에 걸릴 거래다. 시작 직전에 다시 보고, 0이 아니면 그 거래가 끝난 뒤 다시 돌린다. E는 자동으로 고치므로 멈추지 않는다.
-- 마지막 줄에 end reached가 없으면 결과를 쓰지 않는다.
BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '60s';

WITH history AS (
    SELECT max(version::int) FILTER (WHERE success AND version ~ '^[0-9]+$') AS top,
           count(*) FILTER (WHERE NOT success) AS failed
      FROM public.flyway_schema_history
), owner AS (
    SELECT relowner AS id FROM pg_class WHERE oid = 'public.flyway_schema_history'::regclass
), new_columns (relation, name) AS (
    VALUES
              ('app_user','email_linked_at'), ('app_user','kakao_linked_at'), ('app_user','signup_privacy_version'),
              ('billing_invoice','service_period_end'), ('contract','imported'),
              ('contract_status_history','change_origin'), ('customer_consultation','contact_method'),
              ('customer_consultation_revision','previous_contact_method'), ('customer_demand_condition','deleted_at'),
              ('customer_demand_condition','deleted_by_membership_id'), ('customer_demand_condition','end_reason'),
              ('customer_demand_condition','ended_at'), ('customer_demand_condition','ended_by_membership_id'),
              ('customer_demand_condition','office_id'), ('deletion_pending_object','attempt_count'),
              ('deletion_pending_object','next_attempt_at'), ('export_job','completed_at'),
              ('export_job','period_from'), ('export_job','period_to'), ('export_job','recheck_permission'),
              ('export_job','retry_of_id'), ('export_job','run_token'), ('export_job','scheduled_for'),
              ('export_job','worked_at'), ('import_batch','assignee_membership_id'),
              ('import_batch','corrected_version'), ('import_batch','correction_base_version'),
              ('import_batch','run_attempts'), ('import_batch','run_generation'), ('import_batch','run_heartbeat_at'),
              ('import_batch','run_managing_membership_id'), ('import_batch','run_mapping_version_id'),
              ('import_batch','run_membership_id'), ('import_batch','session_id'),
              ('import_record_link','saved_values'), ('office','business_contact_phone'), ('property','area_source'),
              ('property','area_source_basis'), ('property','area_source_date'), ('property','building_name'),
              ('task','auto_completed_at'), ('task','importance'), ('task','task_kind')
), coordination AS (
    SELECT office_id, manager_membership_id, status, count(*) AS n
      FROM public.visit_coordination GROUP BY 1, 2, 3
), active_property AS (
    SELECT office_id, count(*) AS n FROM public.property_exact_search_row GROUP BY 1
), customer_actual AS (
    SELECT office_id, count(*) FILTER (WHERE deleted_at IS NULL) AS active,
           count(*) FILTER (WHERE deleted_at IS NULL AND NOT has_role_relation) AS unrelated
      FROM public.customer GROUP BY 1
), customer_stored AS (
    SELECT office_id, sum(active) AS active, sum(unrelated) AS unrelated
      FROM (SELECT office_id, active_count AS active, no_relation_count AS unrelated
              FROM public.customer_summary_count
            UNION ALL
            SELECT office_id, active_delta, no_relation_delta FROM public.customer_summary_delta) s
     GROUP BY 1
), checks (ord, item, n) AS (
    SELECT 1, 'A1 실패한 마이그레이션 이력', failed FROM history
    UNION ALL
    SELECT 2, 'A2 가장 높은 버전이 132가 아님', (top IS DISTINCT FROM 132)::int FROM history
    UNION ALL
    SELECT 3, 'A3 권한 적용 표시가 132가 아님',
           (coalesce(obj_description('public.flyway_schema_history'::regclass, 'pg_class'), '')
              NOT LIKE 'sairo-split-g____s-through=132')::int
    UNION ALL
    SELECT 4, 'A4 새로 만들 표가 이미 있음', count(*) FROM pg_class
     WHERE relnamespace = 'public'::regnamespace AND relkind IN ('r', 'p', 'v', 'm') AND relname IN (
              'bulk_job', 'bulk_job_item', 'contract_notice_timing', 'demand_match_exclusion', 'export_audit_event',
              'export_schedule', 'import_session', 'import_upload', 'import_upload_part', 'recent_record',
              'view_preference', 'work_edit_event')
    UNION ALL
    SELECT 5, 'A5 새로 만들 색인 이름이 이미 있음', count(*) FROM pg_class
     WHERE relnamespace = 'public'::regnamespace AND relname IN (
              'ix_bulk_job_active', 'ix_bulk_job_finished', 'ix_bulk_job_item_result', 'ix_bulk_job_office',
              'ix_bulk_job_source_batch', 'ix_contract_active_office_count', 'ix_contract_duplicate_of',
              'ix_contract_fee_contract', 'ix_contract_fee_due', 'ix_contract_fee_transaction_fee',
              'ix_contract_followup_task_contract', 'ix_contract_office_balance_due', 'ix_contract_office_lease_end',
              'ix_contract_office_lease_start', 'ix_contract_office_signed_date', 'ix_contract_payment_schedule_date',
              'ix_contract_payment_transaction_schedule', 'ix_contract_previous', 'ix_contract_property',
              'ix_customer_consultation_revision_consultation', 'ix_customer_demand_condition_office_recent',
              'ix_customer_demand_region_condition', 'ix_customer_office_manager_archived',
              'ix_customer_office_manager_created', 'ix_customer_office_manager_created_archived',
              'ix_customer_office_manager_updated', 'ix_customer_property_interest_property',
              'ix_demand_match_exclusion_condition', 'ix_demand_match_exclusion_property', 'ix_export_audit_event_job',
              'ix_export_audit_event_office', 'ix_export_schedule_due', 'ix_import_batch_executing',
              'ix_import_batch_session', 'ix_import_record_link_batch', 'ix_import_session_office',
              'ix_import_session_running', 'ix_import_upload_active', 'ix_import_upload_document_open',
              'ix_import_upload_office', 'ix_import_upload_session', 'ix_property_access_approval_property',
              'ix_property_building_name_trgm', 'ix_property_offer_active_cover', 'ix_property_offer_property_status',
              'ix_property_office_building_key', 'ix_property_office_listed_updated', 'ix_property_office_name_active',
              'ix_property_office_name_archived', 'ix_property_owner_occupant_current_cover',
              'ix_property_photo_object_key', 'ix_property_photo_property_order', 'ix_recent_record_member_viewed',
              'ix_recent_record_target', 'ix_task_assignee_marked_todo', 'ix_task_assignee_todo',
              'ix_task_customer_recontact_todo', 'ix_task_office_high_todo', 'ix_task_office_marked_todo',
              'ix_task_office_recontact_todo', 'ix_task_related_property', 'ix_task_source',
              'ix_visit_contact_record_office_property', 'ix_visit_coordination_manager_status',
              'ix_visit_coordination_visit_cover', 'ix_visit_property_apply_grant_property',
              'ix_visit_request_office_pending', 'ix_visit_schedule_item_coordination',
              'ix_visit_schedule_item_office_start_active', 'ix_visit_schedule_item_office_start_scheduled',
              'ix_work_share_office_task', 'uq_demand_match_exclusion_active', 'uq_export_job_retry',
              'uq_export_job_schedule')
    UNION ALL
    SELECT 6, 'A6 더할 열이 이미 있음', count(*)
      FROM new_columns c JOIN pg_attribute a
        ON a.attrelid = to_regclass('public.' || c.relation) AND a.attname = c.name AND NOT a.attisdropped
    UNION ALL
    SELECT 7, 'A7 더할 열의 표가 없음', count(DISTINCT relation)
      FROM new_columns WHERE to_regclass('public.' || relation) IS NULL
    UNION ALL
    SELECT 8, 'A8 새로 만들 함수가 이미 있음', count(*) FROM pg_proc
     WHERE pronamespace = 'public'::regnamespace AND proname IN (
              'billing_guard_first_paid_service_period', 'sairo_clear_stale_login_link_time',
              'sairo_consultation_revision_contact_method', 'sairo_demand_condition_deleted_changed',
              'sairo_recent_record_cleanup', 'sairo_recent_record_merge_cleanup', 'sairo_set_demand_condition_office',
              'sairo_stored_file_in_use')
    UNION ALL
    SELECT 9, 'A9 새로 만들 트리거가 이미 있음', count(*) FROM pg_trigger
     WHERE NOT tgisinternal AND tgname IN (
              'billing_guard_first_paid_service_period', 'clear_stale_login_link_time',
              'contract_recent_record_cleanup', 'customer_consultation_revision_contact_method',
              'customer_demand_condition_deleted_role_relation', 'customer_demand_condition_office',
              'customer_merge_log_recent_record_cleanup', 'customer_recent_record_cleanup',
              'property_recent_record_cleanup', 'visit_coordination_recent_record_cleanup')
    UNION ALL
    SELECT 10, 'A10 새로 만들 제약이 이미 있음', count(*) FROM pg_constraint
     WHERE connamespace = 'public'::regnamespace AND conname IN (
              'ck_contract_status_history_change_origin', 'ck_customer_demand_condition_end',
              'ck_export_audit_event_job', 'ck_export_job_period', 'ck_import_upload_owner', 'ck_property_area_source',
              'customer_consultation_contact_method_check',
              'customer_consultation_revision_previous_contact_method_check', 'task_importance_check',
              'task_task_kind_check')
    UNION ALL
    SELECT 11, 'A11 바꿀 제약 셋 가운데 없는 것', 3 - count(*) FROM pg_constraint
     WHERE (conrelid, conname) IN (
              ('public.task'::regclass, 'task_source_type_check'),
              ('public.export_job'::regclass, 'export_job_status_check'),
              ('public.notification'::regclass, 'notification_notification_type_check'))
    UNION ALL
    SELECT 12, 'A12 V148과 같은 계약 색인이 다른 이름으로 있음', count(*)
      FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
     WHERE i.indrelid = 'public.contract'::regclass AND c.relname <> 'ix_contract_active_office_count'
       AND NOT i.indisunique AND pg_get_indexdef(i.indexrelid)
           LIKE '% ON public.contract USING btree (office\_id) WHERE (duplicate\_excluded\_at IS NULL)'
    UNION ALL
    SELECT 13, 'A13 쓸 수 없는 상태의 색인', count(*)
      FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
     WHERE c.relnamespace = 'public'::regnamespace AND NOT (i.indisvalid AND i.indisready)
    UNION ALL
    SELECT 14, 'A14 주인이 다른 표와 순번', count(*) FROM pg_class c, owner
     WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p', 'S', 'v', 'm')
       AND c.relowner <> owner.id
    UNION ALL
    SELECT 15, 'A15 주인이 다른 함수', count(*) FROM pg_proc p, owner
     WHERE p.pronamespace = 'public'::regnamespace AND p.proowner <> owner.id
       AND NOT EXISTS (SELECT FROM pg_depend d WHERE d.classid = 'pg_proc'::regclass
                          AND d.objid = p.oid AND d.deptype = 'e')
    UNION ALL
    SELECT 16, 'A16 gin_trgm_ops가 public에 없음', 1 - count(*) FROM pg_opclass o JOIN pg_am a ON a.oid = o.opcmethod
     WHERE o.opcname = 'gin_trgm_ops' AND a.amname = 'gin' AND o.opcnamespace = 'public'::regnamespace
    UNION ALL
    SELECT 20, 'B1 내보내기 상태가 새 목록에 없음 (V145)', count(*) FROM public.export_job
     WHERE status NOT IN ('PENDING', 'COMPLETED', 'FAILED', 'CANCELLED')
    UNION ALL
    SELECT 21, 'B2 알림 종류가 새 목록에 없음 (V145)', count(*) FROM public.notification
     WHERE notification_type NOT IN (
              'OFFICE_REVIEW', 'MEMBERSHIP_APPROVAL_NEEDED', 'INVITATION', 'ASSIGNEE_CHANGED', 'VISIT_SCHEDULED',
              'VISIT_CONFIRMED', 'VISIT_RESCHEDULE_NEEDED', 'VISIT_COMPLETION_PENDING', 'VISIT_SUPERVISION_CHECK',
              'SECURITY_ALERT', 'NOTICE', 'TRIAL_ENDING', 'PLAN_CHANGED', 'PAYMENT', 'RETURN_SCHEDULED',
              'DELETION_SCHEDULED', 'SUPPORT_REPLY', 'TERMS_CHANGED', 'CONTRACT_EXPIRY', 'OWNER_TRANSFER',
              'PRIVACY_REQUEST', 'CONTRACT_SCHEDULE_DUE', 'COBROKERAGE', 'MEMBERSHIP_RESULT', 'EXPORT_SCHEDULE')
    UNION ALL
    SELECT 22, 'B3 업무 출처가 새 목록에 없음 (V150)', count(*) FROM public.task
     WHERE source_type NOT IN ('MANUAL', 'VISIT', 'CONTRACT_BALANCE', 'CONTRACT_MATURITY',
                               'CONTRACT_INTERIM', 'CONTRACT_MOVE_IN')
    UNION ALL
    SELECT 23, 'B4 희망 조건의 고객 또는 사무소를 찾지 못함 (V134)', count(*)
      FROM public.customer_demand_condition d LEFT JOIN public.customer c ON c.id = d.customer_id
     WHERE c.office_id IS NULL
    UNION ALL
    SELECT 24, 'B5 매물 이름이나 주소가 색인 한도에 가까움 (V136)', count(*) FROM public.property
     WHERE octet_length(name) > 2000 OR octet_length(address) > 2000
    UNION ALL
    SELECT 25, 'B6 사진 파일 경로가 색인 한도에 가까움 (V166)', count(*) FROM public.property_photo
     WHERE octet_length(object_key) > 2000
    UNION ALL
    SELECT 30, 'C1 방문 조율 건수가 원본과 다름 (V107)', count(*)
      FROM coordination a FULL JOIN public.visit_coordination_status_count s
           USING (office_id, manager_membership_id, status)
     WHERE a.n IS DISTINCT FROM s.coordination_count
    UNION ALL
    SELECT 31, 'C2 고객 병합 기록의 역할이나 사무소가 다름 (V107)', count(*)
      FROM public.customer_merge_log l JOIN public.customer c ON c.id = l.merged_customer_id
     WHERE l.merged_role_relation IS DISTINCT FROM c.has_role_relation
        OR l.merged_office_id IS DISTINCT FROM c.office_id
    UNION ALL
    SELECT 32, 'C3 활성 매물 건수가 원본과 다름 (V113)', count(*)
      FROM active_property a FULL JOIN public.property_active_count c USING (office_id)
     WHERE a.n IS DISTINCT FROM c.active_count
    UNION ALL
    SELECT 33, 'C4 고객 요약이 원본과 다름 (V118)', count(*)
      FROM customer_actual a FULL JOIN customer_stored s USING (office_id)
     WHERE coalesce(a.active, 0) <> coalesce(s.active, 0) OR coalesce(a.unrelated, 0) <> coalesce(s.unrelated, 0)
    UNION ALL
    SELECT 34, 'C5 고객 요약이 유효하지 않음 (V118)',
           (NOT coalesce((SELECT bool_and(valid) FROM public.customer_summary_state), false))::int
    UNION ALL
    SELECT 35, 'C6 비회원 링크 문구 넷 가운데 다른 것 (V124)', 4 - count(*)
      FROM public.terms_catalog t JOIN (VALUES
              ('GUEST_LINK_CONSENT_CUSTOMER', '1.0', 'edcee8229218fa31a5ec467e25221fcc3788e0273d04d5d0b30cb0a30336d734'),
              ('GUEST_LINK_CONSENT_APPROVER', '1.0', '70aa3fecc09f3284aecdc51d9a13843d91624a092449f72158b44044ea782f74'),
              ('GUEST_LINK_NOTICE_CUSTOMER', '1.1', '1e3f9990f0299cc67d14c4b5e9c3acdc948267caee1eec8ec2655433af01b850'),
              ('GUEST_LINK_NOTICE_APPROVER', '1.1', '10fd213a95e4d61999e791d20f5b1569dfd145ac7f5bbb36bacd2ce3d047d7b5')
           ) v (code, version, hash)
        ON t.terms_code = v.code AND t.terms_version = v.version AND t.content_hash = v.hash
     WHERE t.category = 'NOTICE' AND t.display_context = 'LINK_NOTICE'
       AND NOT t.required AND NOT t.reconsent_required AND t.effective_at <= now()
    UNION ALL
    SELECT 40, 'D1 준비만 된 거래', count(*) FROM pg_prepared_xacts WHERE database = current_database()
    UNION ALL
    SELECT 50, 'E1 고객의 역할 표시가 관계와 다름 (V101)', count(*) FROM public.customer c
     WHERE c.has_role_relation IS DISTINCT FROM (
              EXISTS (SELECT FROM public.customer_demand_condition d WHERE d.customer_id = c.id)
              OR EXISTS (SELECT FROM public.property_owner_occupant o WHERE o.customer_id = c.id))
    UNION ALL
    SELECT 51, 'E2 매물 검색 행이 원본과 다름 (V109)', count(*)
      FROM (SELECT * FROM public.property WHERE deleted_at IS NULL) p
      FULL JOIN public.property_exact_search_row r USING (id)
     WHERE p.id IS NULL OR r.id IS NULL OR (p.office_id, lower(p.name), lower(coalesce(p.address, '')))
             IS DISTINCT FROM (r.office_id, r.name_folded, r.address_folded)
)
SELECT item AS "항목", n AS "건수" FROM checks ORDER BY ord;

SELECT relname AS "표", greatest(reltuples, 0)::bigint AS "어림 행 수",
       round(pg_total_relation_size(oid) / 1048576.0, 1) AS "크기 MB"
  FROM pg_class
 WHERE relnamespace = 'public'::regnamespace AND relkind = 'r' AND relname IN (
              'app_user', 'billing_invoice', 'contract', 'contract_fee', 'contract_fee_transaction',
              'contract_payment_schedule', 'contract_payment_transaction', 'contract_status_history', 'customer',
              'customer_consultation', 'customer_consultation_revision', 'customer_demand_condition',
              'customer_demand_region', 'customer_merge_log', 'customer_property_interest', 'deletion_pending_object',
              'export_job', 'import_batch', 'import_record_link', 'notification', 'office', 'property',
              'property_access_approval', 'property_offer', 'property_owner_occupant', 'property_photo', 'task',
              'visit_contact_record', 'visit_coordination', 'visit_property_apply_grant', 'visit_request',
              'visit_schedule_item', 'work_share')
 ORDER BY pg_total_relation_size(oid) DESC, relname;

-- D2와 D3은 누구나 볼 수 있는 pg_locks를 5초 간격으로 두 번 본다. 같은 거래가 두 번 다 보이면 센다. 거래 시작 시각은 쓰지 않는다.
-- D2는 public의 어느 표든 잠금을 쥔 거래다. 마이그레이션과 권한 적용을 막는다.
-- D3은 잠금이 없어도 열려 있는 거래까지 모두다. 색인을 만드는 단계를 기다리게 할 수 있다.
SELECT length(set_config('sairo.before', coalesce((
    SELECT string_agg(DISTINCT virtualtransaction, ',') FROM pg_locks
     WHERE pid <> pg_backend_pid() AND virtualtransaction <> '-1/0'), ''), true)) >= 0 AS "첫 번째 봄";

SELECT pg_sleep(5);

WITH kept AS (
    SELECT l.pid, l.virtualtransaction,
           bool_or(l.locktype = 'relation' AND c.oid IS NOT NULL) AS holds_relation
      FROM pg_locks l
      JOIN pg_stat_activity a ON a.pid = l.pid AND a.datname = current_database()
      LEFT JOIN pg_class c ON c.oid = l.relation AND l.database = a.datid AND c.relkind IN ('r', 'p')
                          AND c.relnamespace = 'public'::regnamespace
     WHERE l.pid <> pg_backend_pid()
       AND l.virtualtransaction = ANY (string_to_array(current_setting('sairo.before'), ','))
     GROUP BY 1, 2
)
SELECT 'D2 5초 넘게 표 잠금을 쥔 다른 거래' AS "항목", count(*) FILTER (WHERE holds_relation) AS "건수" FROM kept
UNION ALL
SELECT 'D3 5초 넘게 열려 있는 다른 거래', count(*) FROM kept;

SELECT 'end reached', now();

ROLLBACK;
