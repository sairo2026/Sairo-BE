-- split-migration: V169__cover_first_home_and_property_reads.sql
-- split-steps: build
-- split-rollback: yes
SET search_path = pg_catalog;

SELECT (SELECT count(*) = 1 AND bool_and(success AND script = 'V169__cover_first_home_and_property_reads.sql')
        FROM public.flyway_schema_history WHERE version = '169')
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_visit_schedule_item_office_start_active', 'public.visit_schedule_item', 'CREATE INDEX ix_visit_schedule_item_office_start_active ON public.visit_schedule_item USING btree (office_id, scheduled_start_at) WHERE ((result)::text <> ''CANCELLED''::text)'),
        ('ix_property_owner_occupant_current_cover', 'public.property_owner_occupant', 'CREATE INDEX ix_property_owner_occupant_current_cover ON public.property_owner_occupant USING btree (property_id, role, start_date) INCLUDE (id, office_id, customer_id, end_date)'),
        ('ix_property_offer_active_cover', 'public.property_offer', 'CREATE INDEX ix_property_offer_active_cover ON public.property_offer USING btree (property_id) INCLUDE (id, deal_type, status, sale_price, deposit_amount, monthly_rent_amount, premium_amount) WHERE ((status)::text = ANY ((ARRAY[''AVAILABLE''::character varying, ''NEGOTIATING''::character varying])::text[]))'),
        ('ix_visit_coordination_visit_cover', 'public.visit_coordination', 'CREATE INDEX ix_visit_coordination_visit_cover ON public.visit_coordination USING btree (id) INCLUDE (office_id, status, customer_id)'),
        ('ix_visit_candidate_property_visit_cover', 'public.visit_candidate_property', 'CREATE INDEX ix_visit_candidate_property_visit_cover ON public.visit_candidate_property USING btree (id) INCLUDE (coordination_id, property_id)'),
        ('ix_task_related_property', 'public.task', 'CREATE INDEX ix_task_related_property ON public.task USING btree (related_property_id) WHERE (related_property_id IS NOT NULL)')
    ) AS want(name, relation, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name)
          AND i.indrelid = want.relation::regclass
          AND i.indisvalid AND i.indisready AND i.indislive
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
