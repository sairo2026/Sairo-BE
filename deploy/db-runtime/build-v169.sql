\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '30min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_address_detail_search.v126', 0));
SELECT pg_advisory_lock(hashtextextended('sairo.office_list_indexes', 0));

DO $$
BEGIN
    IF NOT (SELECT count(*) = 1 AND bool_and(success AND script = 'V169__cover_first_home_and_property_reads.sql')
        FROM public.flyway_schema_history WHERE version = '169') THEN
        RAISE EXCEPTION 'V169 requires its migration';
    END IF;
    IF EXISTS (
        SELECT FROM (VALUES
            ('ix_visit_schedule_item_office_start_active', 'public.visit_schedule_item', 'CREATE INDEX ix_visit_schedule_item_office_start_active ON public.visit_schedule_item USING btree (office_id, scheduled_start_at) WHERE ((result)::text <> ''CANCELLED''::text)'),
            ('ix_property_owner_occupant_current_cover', 'public.property_owner_occupant', 'CREATE INDEX ix_property_owner_occupant_current_cover ON public.property_owner_occupant USING btree (property_id, role, start_date) INCLUDE (id, office_id, customer_id, end_date)'),
            ('ix_property_offer_active_cover', 'public.property_offer', 'CREATE INDEX ix_property_offer_active_cover ON public.property_offer USING btree (property_id) INCLUDE (id, deal_type, status, sale_price, deposit_amount, monthly_rent_amount, premium_amount) WHERE ((status)::text = ANY ((ARRAY[''AVAILABLE''::character varying, ''NEGOTIATING''::character varying])::text[]))'),
            ('ix_visit_coordination_visit_cover', 'public.visit_coordination', 'CREATE INDEX ix_visit_coordination_visit_cover ON public.visit_coordination USING btree (id) INCLUDE (office_id, status, customer_id)'),
            ('ix_visit_candidate_property_visit_cover', 'public.visit_candidate_property', 'CREATE INDEX ix_visit_candidate_property_visit_cover ON public.visit_candidate_property USING btree (id) INCLUDE (coordination_id, property_id)'),
            ('ix_task_related_property', 'public.task', 'CREATE INDEX ix_task_related_property ON public.task USING btree (related_property_id) WHERE (related_property_id IS NOT NULL)')
        ) AS want(name, relation, definition)
        JOIN pg_index i ON i.indexrelid = to_regclass('public.' || want.name)
        WHERE i.indrelid <> want.relation::regclass
           OR pg_get_indexdef(i.indexrelid) <> want.definition) THEN
        RAISE EXCEPTION 'V169 index has an unexpected definition';
    END IF;
END $$;

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace AND NOT i.indisvalid
  AND c.relname IN ('ix_visit_schedule_item_office_start_active', 'ix_property_owner_occupant_current_cover', 'ix_property_offer_active_cover', 'ix_visit_coordination_visit_cover', 'ix_visit_candidate_property_visit_cover', 'ix_task_related_property')
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_schedule_item_office_start_active ON public.visit_schedule_item (office_id, scheduled_start_at) WHERE result <> 'CANCELLED';
COMMENT ON INDEX public.ix_visit_schedule_item_office_start_active IS '일별·기간별 방문 건수를 셀 때 같은 시각의 일정을 모아 적은 쪽만 읽는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_owner_occupant_current_cover ON public.property_owner_occupant (property_id, role, start_date) INCLUDE (id, office_id, customer_id, end_date);
COMMENT ON INDEX public.ix_property_owner_occupant_current_cover IS '매물 목록의 현재 소유자와 점유자를 표를 읽지 않고 찾는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_offer_active_cover ON public.property_offer (property_id) INCLUDE (id, deal_type, status, sale_price, deposit_amount, monthly_rent_amount, premium_amount) WHERE status IN ('AVAILABLE','NEGOTIATING');
COMMENT ON INDEX public.ix_property_offer_active_cover IS '매물 목록의 진행 중 거래 조건을 표를 읽지 않고 찾는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_coordination_visit_cover ON public.visit_coordination (id) INCLUDE (office_id, status, customer_id);
COMMENT ON INDEX public.ix_visit_coordination_visit_cover IS '방문 목록이 조율의 상태와 고객을 표를 읽지 않고 찾는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_candidate_property_visit_cover ON public.visit_candidate_property (id) INCLUDE (coordination_id, property_id);
COMMENT ON INDEX public.ix_visit_candidate_property_visit_cover IS '방문 목록이 후보 매물의 조율과 매물 번호를 표를 읽지 않고 찾는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_related_property ON public.task (related_property_id) WHERE related_property_id IS NOT NULL;
COMMENT ON INDEX public.ix_task_related_property IS '매물에 걸린 업무를 찾는 색인이다';

DO $$
BEGIN
    IF (SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
        WHERE c.relnamespace = 'public'::regnamespace AND i.indisvalid AND i.indisready
          AND c.relname IN ('ix_visit_schedule_item_office_start_active', 'ix_property_owner_occupant_current_cover', 'ix_property_offer_active_cover', 'ix_visit_coordination_visit_cover', 'ix_visit_candidate_property_visit_cover', 'ix_task_related_property')) <> 6 THEN
        RAISE EXCEPTION 'V169 did not finish with valid indexes';
    END IF;
END $$;

SELECT pg_advisory_unlock(hashtextextended('sairo.office_list_indexes', 0));
SELECT pg_advisory_unlock(hashtextextended('sairo.property_address_detail_search.v126', 0));
