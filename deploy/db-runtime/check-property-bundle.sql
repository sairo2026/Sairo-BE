BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '10s';
SELECT '이전 6개 적용' AS item, count(*) = 6 AS ok FROM public.flyway_schema_history
  WHERE success AND version IN ('133','134','135','136','137','138')
UNION ALL SELECT '실패한 이전 없음', NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success)
UNION ALL SELECT '색인 10개 유효', count(*) = 10 FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
  WHERE c.relnamespace = 'public'::regnamespace AND i.indisvalid AND i.indisready AND c.relname IN (
    'ix_property_office_name_active','ix_property_office_name_archived','ix_property_office_building_key',
    'ix_property_office_listed_updated','ix_property_building_name_trgm','ix_property_photo_property_order',
    'ix_customer_demand_region_condition','ix_customer_demand_condition_office_recent','ix_property_offer_property_status',
    'ix_customer_consultation_revision_consultation')
UNION ALL SELECT '검사 조건 2개 검증', count(*) = 2 FROM pg_constraint
  WHERE convalidated AND conname IN ('ck_customer_demand_condition_end','ck_property_area_source')
UNION ALL SELECT '조건의 사무소가 고객과 같음', NOT EXISTS (
  SELECT FROM public.customer_demand_condition d JOIN public.customer c ON c.id = d.customer_id
  WHERE d.office_id IS DISTINCT FROM c.office_id)
UNION ALL SELECT '트리거 2개 켜짐', count(*) = 2 FROM pg_trigger
  WHERE tgrelid = 'public.customer_demand_condition'::regclass AND tgenabled = 'O'
    AND tgname IN ('customer_demand_condition_office','customer_demand_condition_deleted_role_relation')
UNION ALL SELECT '트리거 함수에 PUBLIC 실행 권한 없음', count(*) = 2 AND NOT bool_or(has_function_privilege('public', p.oid, 'EXECUTE'))
  FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace
    AND p.proname IN ('sairo_set_demand_condition_office','sairo_demand_condition_deleted_changed')
UNION ALL SELECT '두 역할이 새 열을 씀', bool_and(has_column_privilege(r.role, t.tab, t.col, 'SELECT')
    AND has_column_privilege(r.role, t.tab, t.col, 'INSERT') AND has_column_privilege(r.role, t.tab, t.col, 'UPDATE'))
  FROM (VALUES ('sairo_member_runtime'),('sairo_operator_runtime')) r(role)
  CROSS JOIN (VALUES ('public.customer_demand_condition','office_id'),('public.customer_demand_condition','ended_at'),
    ('public.customer_demand_condition','deleted_at'),('public.property','building_name'),('public.property','area_source')) t(tab, col)
UNION ALL SELECT '고객 역할 표시가 맞음', NOT EXISTS (SELECT FROM public.customer c
  WHERE c.has_role_relation IS DISTINCT FROM (
    EXISTS (SELECT FROM public.customer_demand_condition d WHERE d.customer_id = c.id AND d.deleted_at IS NULL)
    OR EXISTS (SELECT FROM public.property_owner_occupant o WHERE o.customer_id = c.id)))
UNION ALL SELECT '스위치가 꺼진 동안 끝내거나 삭제한 조건 없음', NOT EXISTS (
  SELECT FROM public.customer_demand_condition WHERE ended_at IS NOT NULL OR deleted_at IS NOT NULL);
ROLLBACK;
