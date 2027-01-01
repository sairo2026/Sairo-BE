\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '30min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_address_detail_search.v126', 0));
SELECT pg_advisory_lock(hashtextextended('sairo.office_list_indexes', 0));

DO $$
BEGIN
    IF NOT (SELECT count(*) = 1 AND bool_and(success AND script = 'V161__add_office_business_contact_phone.sql')
        FROM public.flyway_schema_history WHERE version = '161') THEN
        RAISE EXCEPTION 'V161 requires its migration';
    END IF;
    IF EXISTS (
        SELECT FROM (VALUES
            ('ix_task_related_property', 'public.task', 'CREATE INDEX ix_task_related_property ON public.task USING btree (related_property_id) WHERE (related_property_id IS NOT NULL)'),
            ('ix_visit_contact_record_office_property', 'public.visit_contact_record', 'CREATE INDEX ix_visit_contact_record_office_property ON public.visit_contact_record USING btree (office_id, property_id) WHERE (property_id IS NOT NULL)'),
            ('ix_contract_property', 'public.contract', 'CREATE INDEX ix_contract_property ON public.contract USING btree (property_id)'),
            ('ix_customer_property_interest_property', 'public.customer_property_interest', 'CREATE INDEX ix_customer_property_interest_property ON public.customer_property_interest USING btree (property_id)'),
            ('ix_property_access_approval_property', 'public.property_access_approval', 'CREATE INDEX ix_property_access_approval_property ON public.property_access_approval USING btree (property_id)'),
            ('ix_visit_property_apply_grant_property', 'public.visit_property_apply_grant', 'CREATE INDEX ix_visit_property_apply_grant_property ON public.visit_property_apply_grant USING btree (property_id)')
        ) AS want(name, relation, definition)
        JOIN pg_index i ON i.indexrelid = to_regclass('public.' || want.name)
        WHERE i.indrelid <> want.relation::regclass
           OR pg_get_indexdef(i.indexrelid) <> want.definition) THEN
        RAISE EXCEPTION 'V161 index has an unexpected definition';
    END IF;
END $$;

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace AND NOT i.indisvalid
  AND c.relname IN ('ix_task_related_property', 'ix_visit_contact_record_office_property',
                    'ix_contract_property', 'ix_customer_property_interest_property',
                    'ix_property_access_approval_property', 'ix_visit_property_apply_grant_property')
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_related_property ON public.task (related_property_id) WHERE related_property_id IS NOT NULL;
COMMENT ON INDEX public.ix_task_related_property IS '매물에 걸린 업무를 찾는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_contact_record_office_property ON public.visit_contact_record (office_id, property_id) WHERE property_id IS NOT NULL;
COMMENT ON INDEX public.ix_visit_contact_record_office_property IS '매물에 걸린 방문 연락 기록을 찾는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_property ON public.contract (property_id);
COMMENT ON INDEX public.ix_contract_property IS '매물의 계약을 찾는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_customer_property_interest_property ON public.customer_property_interest (property_id);
COMMENT ON INDEX public.ix_customer_property_interest_property IS '매물에 관심을 둔 고객을 찾는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_access_approval_property ON public.property_access_approval (property_id);
COMMENT ON INDEX public.ix_property_access_approval_property IS '매물의 출입 승인을 찾는 색인이다';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_visit_property_apply_grant_property ON public.visit_property_apply_grant (property_id);
COMMENT ON INDEX public.ix_visit_property_apply_grant_property IS '매물의 방문 신청 허용을 찾는 색인이다';

DO $$
BEGIN
    IF (SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
        WHERE c.relnamespace = 'public'::regnamespace AND i.indisvalid AND i.indisready AND i.indislive
          AND c.relname IN ('ix_task_related_property', 'ix_visit_contact_record_office_property',
                    'ix_contract_property', 'ix_customer_property_interest_property',
                    'ix_property_access_approval_property', 'ix_visit_property_apply_grant_property')) <> 6 THEN
        RAISE EXCEPTION 'V161 did not finish with valid indexes';
    END IF;
END $$;

SELECT pg_advisory_unlock(hashtextextended('sairo.office_list_indexes', 0));
SELECT pg_advisory_unlock(hashtextextended('sairo.property_address_detail_search.v126', 0));
