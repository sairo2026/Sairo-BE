SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

ALTER TABLE public.office ADD COLUMN business_contact_phone varchar(30);

COMMENT ON COLUMN public.office.business_contact_phone IS '고객과 승인자에게 보이는 사무소 업무 연락처다. 값이 없으면 대표 연락처를 보인다';

DO $$
DECLARE
    deferred boolean := current_setting('sairo.defer_customer_phone_pair_backfill', true)
                        IS NOT DISTINCT FROM 'on';
    want record;
BEGIN
    FOR want IN
        SELECT * FROM (VALUES
            ('ix_task_related_property', 'public.task',
             'CREATE INDEX ix_task_related_property ON public.task USING btree (related_property_id) WHERE (related_property_id IS NOT NULL)',
             '매물에 걸린 업무를 찾는 색인이다'),
            ('ix_visit_contact_record_office_property', 'public.visit_contact_record',
             'CREATE INDEX ix_visit_contact_record_office_property ON public.visit_contact_record USING btree (office_id, property_id) WHERE (property_id IS NOT NULL)',
             '매물에 걸린 방문 연락 기록을 찾는 색인이다')
        ) AS v(name, relation, definition, note)
    LOOP
        IF to_regclass('public.' || want.name) IS NULL THEN
            IF NOT deferred THEN
                EXECUTE want.definition;
                EXECUTE format('COMMENT ON INDEX public.%I IS %L', want.name, want.note);
            END IF;
        ELSIF NOT EXISTS (
            SELECT FROM pg_catalog.pg_index i
            WHERE i.indexrelid = to_regclass('public.' || want.name)
              AND i.indrelid = want.relation::regclass
              AND pg_get_indexdef(i.indexrelid) = want.definition
              AND i.indislive AND ((i.indisvalid AND i.indisready) OR deferred)
        ) THEN
            RAISE EXCEPTION 'V161 % is invalid or has an unexpected definition', want.name;
        END IF;
    END LOOP;
END $$;
