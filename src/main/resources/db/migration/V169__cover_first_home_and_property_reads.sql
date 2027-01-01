SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
DECLARE
    deferred boolean := current_setting('sairo.defer_customer_phone_pair_backfill', true)
                        IS NOT DISTINCT FROM 'on';
    want record;
BEGIN
    FOR want IN
        SELECT * FROM (VALUES
            ('ix_visit_schedule_item_office_start_active', 'public.visit_schedule_item',
             'CREATE INDEX ix_visit_schedule_item_office_start_active ON public.visit_schedule_item USING btree (office_id, scheduled_start_at) WHERE ((result)::text <> ''CANCELLED''::text)',
             'CREATE INDEX ix_visit_schedule_item_office_start_active ON public.visit_schedule_item (office_id, scheduled_start_at) WHERE result <> ''CANCELLED''',
             '일별·기간별 방문 건수를 셀 때 같은 시각의 일정을 모아 적은 쪽만 읽는 색인이다'),
            ('ix_property_owner_occupant_current_cover', 'public.property_owner_occupant',
             'CREATE INDEX ix_property_owner_occupant_current_cover ON public.property_owner_occupant USING btree (property_id, role, start_date) INCLUDE (id, office_id, customer_id, end_date)',
             'CREATE INDEX ix_property_owner_occupant_current_cover ON public.property_owner_occupant (property_id, role, start_date) INCLUDE (id, office_id, customer_id, end_date)',
             '매물 목록의 현재 소유자와 점유자를 표를 읽지 않고 찾는 색인이다'),
            ('ix_property_offer_active_cover', 'public.property_offer',
             'CREATE INDEX ix_property_offer_active_cover ON public.property_offer USING btree (property_id) INCLUDE (id, deal_type, status, sale_price, deposit_amount, monthly_rent_amount, premium_amount) WHERE ((status)::text = ANY ((ARRAY[''AVAILABLE''::character varying, ''NEGOTIATING''::character varying])::text[]))',
             'CREATE INDEX ix_property_offer_active_cover ON public.property_offer (property_id) INCLUDE (id, deal_type, status, sale_price, deposit_amount, monthly_rent_amount, premium_amount) WHERE status IN (''AVAILABLE'',''NEGOTIATING'')',
             '매물 목록의 진행 중 거래 조건을 표를 읽지 않고 찾는 색인이다'),
            ('ix_visit_coordination_visit_cover', 'public.visit_coordination',
             'CREATE INDEX ix_visit_coordination_visit_cover ON public.visit_coordination USING btree (id) INCLUDE (office_id, status, customer_id)',
             'CREATE INDEX ix_visit_coordination_visit_cover ON public.visit_coordination (id) INCLUDE (office_id, status, customer_id)',
             '방문 목록이 조율의 상태와 고객을 표를 읽지 않고 찾는 색인이다'),
            ('ix_visit_candidate_property_visit_cover', 'public.visit_candidate_property',
             'CREATE INDEX ix_visit_candidate_property_visit_cover ON public.visit_candidate_property USING btree (id) INCLUDE (coordination_id, property_id)',
             'CREATE INDEX ix_visit_candidate_property_visit_cover ON public.visit_candidate_property (id) INCLUDE (coordination_id, property_id)',
             '방문 목록이 후보 매물의 조율과 매물 번호를 표를 읽지 않고 찾는 색인이다'),
            ('ix_task_related_property', 'public.task',
             'CREATE INDEX ix_task_related_property ON public.task USING btree (related_property_id) WHERE (related_property_id IS NOT NULL)',
             'CREATE INDEX ix_task_related_property ON public.task (related_property_id) WHERE related_property_id IS NOT NULL',
             '매물에 걸린 업무를 찾는 색인이다')
        ) AS v(name, relation, definition, statement, note)
    LOOP
        IF to_regclass('public.' || want.name) IS NULL THEN
            IF NOT deferred THEN
                EXECUTE want.statement;
                EXECUTE format('COMMENT ON INDEX public.%I IS %L', want.name, want.note);
            END IF;
        ELSIF NOT EXISTS (
            SELECT FROM pg_catalog.pg_index i
            WHERE i.indexrelid = to_regclass('public.' || want.name)
              AND i.indrelid = want.relation::regclass
              AND pg_get_indexdef(i.indexrelid) = want.definition
              AND i.indislive AND ((i.indisvalid AND i.indisready) OR deferred)
        ) THEN
            RAISE EXCEPTION 'V169 % is invalid or has an unexpected definition', want.name;
        END IF;
    END LOOP;
END $$;
