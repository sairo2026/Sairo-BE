SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

ALTER TABLE public.customer_demand_condition ADD COLUMN office_id bigint;

COMMENT ON COLUMN public.customer_demand_condition.office_id IS '고객의 사무소. 매물에서 희망 고객을 찾을 때 쓰며 트리거가 채운다.';

CREATE FUNCTION public.sairo_set_demand_condition_office() RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    SELECT c.office_id INTO NEW.office_id FROM public.customer c WHERE c.id = NEW.customer_id;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_set_demand_condition_office() FROM PUBLIC;

CREATE TRIGGER customer_demand_condition_office
BEFORE INSERT OR UPDATE OF customer_id ON public.customer_demand_condition
FOR EACH ROW EXECUTE FUNCTION public.sairo_set_demand_condition_office();

DO $$
DECLARE
    target record;
    existing oid;
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        UPDATE public.customer_demand_condition d
        SET office_id = c.office_id
        FROM public.customer c
        WHERE c.id = d.customer_id AND d.office_id IS NULL;

        FOR target IN
            SELECT * FROM (VALUES
                ('ix_customer_demand_condition_office_recent', 'public.customer_demand_condition',
                 'ON public.customer_demand_condition USING btree (office_id, id DESC)'),
                ('ix_customer_demand_region_condition', 'public.customer_demand_region',
                 'ON public.customer_demand_region USING btree (demand_condition_id)'),
                ('ix_property_office_listed_updated', 'public.property',
                 'ON public.property USING btree (office_id, updated_at DESC, id DESC)'
                 || ' WHERE ((deleted_at IS NULL) AND ((registration_stage)::text = ''ACTIVE''::text))')
            ) AS indexes(name, relation, definition)
        LOOP
            existing := to_regclass('public.' || target.name);
            IF existing IS NULL THEN
                EXECUTE format('CREATE INDEX %I %s', target.name, target.definition);
            ELSIF NOT EXISTS (
                SELECT FROM pg_catalog.pg_index i
                WHERE i.indexrelid = existing
                  AND i.indrelid = target.relation::regclass
                  AND i.indisvalid AND i.indisready
                  AND pg_get_indexdef(i.indexrelid)
                      = format('CREATE INDEX %I %s', target.name, target.definition)
            ) THEN
                RAISE EXCEPTION '% is invalid or has an unexpected definition', target.name;
            END IF;
        END LOOP;
    END IF;
END;
$$;
